package com.example.theoven

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.tasks.await
import java.io.ByteArrayOutputStream

/**
 * Firestore-backed order store. [OrderManager] is kept as the local
 * cache/fallback so the app works fully offline.
 *
 * Firestore schema (matches the admin panel — theoven-admin/src/lib/types.ts):
 *   orders/{orderId} = {
 *     customerId, customerName, phone,
 *     type: "delivery" | "pickup" | "dine-in",
 *     status: "pending" | "confirmed" | "preparing" | "ready" |
 *             "out_for_delivery" | "delivered" | "picked_up" | "served" |
 *             "completed" | "cancelled",          // workflow status, driven by the admin
 *     paymentStatus: "unpaid" | "pending_verification" | "approved" |
 *                    "rejected" | "cash_due" | "cash_collected",
 *     paymentMethod: "online" | "cod",
 *     paymentBank, paymentScreenshotUrl, paymentScreenshotBase64,
 *     address, tableNumber,
 *     items: [{ name, quantity, price, size }],
 *     subtotal, deliveryFee, total,
 *     createdAt, updatedAt
 *   }
 *
 * Workflow status and payment status are SEPARATE fields. The admin drives
 * `status` (pending -> confirmed -> preparing -> ...); the app only ever
 * writes `status = "pending"` at creation and reports `paymentStatus`.
 *
 * NOTE on Storage: this Firebase project is on the Spark plan, where Cloud
 * Storage requires Blaze, so screenshot uploads normally fail. The payment
 * proof is therefore embedded in the order document itself as a downscaled
 * base64 data URL (paymentScreenshotBase64) at creation time, so the admin
 * always sees it. A Storage upload is still attempted afterwards; if it
 * succeeds the document is updated with paymentScreenshotUrl.
 *
 * NOTE on rules: the published firestore.rules let customers CREATE their
 * own orders but only ADMINS may update them, so the post-create
 * screenshot-URL update below is best-effort and is rejected under the
 * current rules — the order itself is never affected, and the base64 proof
 * is already in the document. If the rules are ever relaxed to let a
 * customer update their own order's screenshot fields, the URL update will
 * start working with no app change.
 */
object FirestoreOrderRepository {

    private const val TAG = "FirestoreOrders"
    private const val COLLECTION = "orders"

    // ---------------- status mapping ----------------

    /** Admin workflow statuses (the `status` field). */
    val WORKFLOW_STATUSES = setOf(
        "pending", "confirmed", "preparing", "ready", "out_for_delivery",
        "delivered", "picked_up", "served", "completed", "cancelled"
    )

    /** Local payment enum -> Firestore paymentStatus string. */
    fun PaymentStatus.toFirestorePaymentStatus(): String = when (this) {
        PaymentStatus.PENDING_VERIFICATION -> "pending_verification"
        PaymentStatus.APPROVED -> "approved"
        PaymentStatus.REJECTED -> "rejected"
        PaymentStatus.COD_CONFIRMED -> "cash_due"
    }

    /**
     * Firestore paymentStatus string -> local enum.
     * ONLY payment values are mapped here. Workflow values such as
     * "confirmed" must never be treated as a payment state — the workflow
     * status lives in the separate `status` field.
     */
    fun String.toPaymentStatus(): PaymentStatus = when (lowercase()) {
        "pending_verification", "unpaid" -> PaymentStatus.PENDING_VERIFICATION
        "approved" -> PaymentStatus.APPROVED
        "rejected" -> PaymentStatus.REJECTED
        "cash_due", "cash_collected", "cod_confirmed", "cod" -> PaymentStatus.COD_CONFIRMED
        else -> PaymentStatus.PENDING_VERIFICATION
    }

    /** Normalises any string to a valid workflow status; unknown -> "pending". */
    fun String.toWorkflowStatus(): String =
        lowercase().takeIf { it in WORKFLOW_STATUSES } ?: "pending"

    private fun String.normalizeOrderType(): String = when {
        contains("pick", ignoreCase = true) -> "pickup"
        contains("dine", ignoreCase = true) -> "dine-in"
        else -> "delivery"
    }

    private fun PaymentMethod.toFirestoreMethod(): String = when (this) {
        PaymentMethod.BANK_TRANSFER -> "online"
        PaymentMethod.CASH_ON_DELIVERY -> "cod"
    }

    // ---------------- create ----------------

    /**
     * Writes the order document to Firestore. The local [OrderModel.orderId]
     * (a full UUID) is used as the Firestore document ID so the app and the
     * admin panel agree.
     *
     * The document is written FIRST, with status="pending" and the correct
     * paymentStatus/paymentMethod. The payment proof is embedded in that same
     * first write as a downscaled base64 data URL (paymentScreenshotBase64),
     * so it is visible in the admin panel even though Storage is unavailable
     * on the Spark plan and the rules do not let customers update orders.
     * A Storage upload is then attempted; if it succeeds the document is
     * updated with paymentScreenshotUrl (best-effort — rejected under the
     * current rules, which is fine because the base64 proof is already there).
     *
     * Returns Result.success(documentId) or Result.failure(exception).
     * A screenshot failure never fails the order.
     */
    suspend fun createOrder(context: Context, order: OrderModel): Result<String> = runCatching {
        val uid = requireNotNull(FirebaseHelper.currentUid) {
            "User must be signed in to place an order."
        }

        // Aggregate cart lines by (name + details); CartItem already carries
        // unitPrice + quantity after the app refactor.
        val itemsPayload = order.items
            .groupBy { it.name to it.details }
            .map { (key, lines) ->
                val (name, details) = key
                mapOf(
                    "name" to name,
                    "quantity" to lines.sumOf { it.quantity },
                    "price" to lines.first().unitPrice,
                    "size" to details
                )
            }

        val subtotal = (order.totalAmount - order.deliveryFee).coerceAtLeast(0)
        val isDineIn = order.orderType.normalizeOrderType() == "dine-in"

        // Payment proof, prepared locally BEFORE the write so it can ride
        // along in the first (and only guaranteed) document write.
        val screenshotBase64: String? = order.screenshotUri
            ?.takeIf { it.isNotBlank() }
            ?.let { screenshotToBase64(context, it) }

        // 1) Write the order document FIRST.
        val payload = hashMapOf<String, Any?>(
            "customerId" to uid,
            "customerName" to order.customerName,
            "phone" to order.customerPhone,
            "type" to order.orderType.normalizeOrderType(),
            "status" to "pending",
            "paymentStatus" to order.status.toFirestorePaymentStatus(),
            "paymentMethod" to order.paymentMethod.toFirestoreMethod(),
            "paymentBank" to order.selectedBankName,
            "paymentScreenshotUrl" to null,
            "paymentScreenshotBase64" to screenshotBase64,
            "address" to if (isDineIn) "" else order.deliveryAddress,
            "tableNumber" to if (isDineIn) order.deliveryAddress else null,
            "items" to itemsPayload,
            "subtotal" to subtotal,
            "deliveryFee" to order.deliveryFee,
            "total" to order.totalAmount,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )

        FirebaseHelper.firestore.collection(COLLECTION)
            .document(order.orderId)
            .set(payload)
            .await()

        // 2) Best-effort Storage upload of the full screenshot. On the Spark
        //    plan this normally fails; the base64 proof above already covers
        //    the admin panel, so any failure here is harmless.
        order.screenshotUri?.takeIf { it.isNotBlank() }?.let { uriString ->
            try {
                val url = uploadScreenshot(uid, order.orderId, Uri.parse(uriString))
                // Best-effort: the published rules only let admins update
                // orders, so this may be rejected — the base64 proof is
                // already in the document, nothing is lost.
                FirebaseHelper.firestore.collection(COLLECTION)
                    .document(order.orderId)
                    .update(
                        mapOf(
                            "paymentScreenshotUrl" to url,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                    .await()
            } catch (e: Exception) {
                Log.w(TAG, "Screenshot URL update skipped: ${e.message}")
            }
        }

        order.orderId
    }

    /**
     * Uploads a payment screenshot to Firebase Storage at
     * paymentProofs/{uid}/{orderId}.jpg (the path allowed by storage.rules).
     * @throws Exception when Storage is unavailable (e.g. Spark plan).
     */
    private suspend fun uploadScreenshot(uid: String, orderId: String, localUri: Uri): String {
        val ref = FirebaseHelper.storage.reference
            .child("paymentProofs/$uid/$orderId.jpg")
        ref.putFile(localUri).await()
        return ref.downloadUrl.await().toString()
    }

    /**
     * Downscales a screenshot to max 800px wide (JPEG quality 60) and returns
     * it as a "data:image/jpeg;base64,..." string, small enough to live inside
     * a Firestore document (well under the 1 MB limit). Returns null when the
     * image cannot be read. Never throws.
     */
    private fun screenshotToBase64(context: Context, uriString: String): String? {
        return try {
            val uri = Uri.parse(uriString)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 800) sample *= 2
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOptions)
            } ?: return null
            val scaled = if (bitmap.width > 800) {
                val height = (bitmap.height * 800f / bitmap.width).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, 800, height, true)
            } else {
                bitmap
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 60, out)
            if (scaled !== bitmap) bitmap.recycle()
            scaled.recycle()
            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "Screenshot downscale failed: ${e.message}")
            null
        }
    }

    // ---------------- pending-sync outbox ----------------

    /**
     * Retries every order that failed to sync earlier (see
     * [OrderManager.enqueuePendingSync]). Returns how many synced.
     * Never throws; a still-failing order stays queued for the next retry.
     */
    suspend fun retryPendingSync(context: Context): Int {
        val pending = OrderManager.getPendingSyncOrders(context)
        var synced = 0
        for (order in pending) {
            val result = createOrder(context, order)
            if (result.isSuccess) {
                OrderManager.removePendingSync(context, order.orderId)
                synced++
            } else {
                Log.w(TAG, "Retry still failing for ${order.orderId}: ${result.exceptionOrNull()?.message}")
            }
        }
        return synced
    }

    // ---------------- read (realtime) ----------------

    /**
     * Realtime listener for the signed-in user's orders, newest first.
     * Sorting is done client-side so no Firestore composite index is needed.
     * Returns the ListenerRegistration — pass it to [stopListening] in onDestroy.
     * Never throws; errors go to [onError].
     */
    fun listenToUserOrders(
        onUpdate: (List<OrderModel>) -> Unit,
        onError: (Exception) -> Unit = {}
    ): ListenerRegistration? {
        val uid = FirebaseHelper.currentUid ?: run {
            onError(IllegalStateException("Not signed in"))
            return null
        }
        return try {
            FirebaseHelper.firestore.collection(COLLECTION)
                .whereEqualTo("customerId", uid)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        onError(error)
                        return@addSnapshotListener
                    }
                    val orders = snapshot?.documents
                        ?.mapNotNull { it.toOrderModel() }
                        .orEmpty()
                        .sortedByDescending { it.timestamp }
                    onUpdate(orders)
                }
        } catch (e: Exception) {
            onError(e)
            null
        }
    }

    fun stopListening(registration: ListenerRegistration?) {
        try {
            registration?.remove()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ---------------- update ----------------

    /**
     * Applies a partial update to an order (refreshes updatedAt automatically).
     *
     * NOTE: the published firestore.rules allow order updates by *admins* only,
     * so this fails for regular users — kept for admin-side use.
     */
    suspend fun updateOrder(
        orderId: String,
        patch: Map<String, Any?>
    ): Result<Unit> = runCatching {
        val data = patch.toMutableMap()
        data["updatedAt"] = FieldValue.serverTimestamp()
        FirebaseHelper.firestore.collection(COLLECTION)
            .document(orderId)
            .update(data)
            .await()
    }

    /**
     * Convenience wrapper for workflow status changes (admin-side use).
     * `status` is the WORKFLOW status (pending/confirmed/preparing/...),
     * never a payment state.
     */
    suspend fun updateOrderStatus(orderId: String, workflowStatus: String): Result<Unit> =
        updateOrder(orderId, mapOf("status" to workflowStatus.toWorkflowStatus()))

    // ---------------- mapping ----------------

    @Suppress("UNCHECKED_CAST")
    private fun DocumentSnapshot.toOrderModel(): OrderModel? {
        val items = (get("items") as? List<Map<String, Any?>>).orEmpty().map { m ->
            CartItem(
                name = m["name"] as? String ?: "Item",
                details = m["size"] as? String ?: "",
                unitPrice = (m["price"] as? Number)?.toInt() ?: 0,
                quantity = (m["quantity"] as? Number)?.toInt() ?: 1
            )
        }
        val paymentMethod = when (getString("paymentMethod")) {
            "online" -> PaymentMethod.BANK_TRANSFER
            else -> PaymentMethod.CASH_ON_DELIVERY
        }
        // Payment state comes from `paymentStatus`. Older documents only have
        // the legacy `status` field, which then carried the payment value.
        val paymentStatusRaw = getString("paymentStatus")
            ?: getString("status")
            ?: "pending_verification"
        return OrderModel(
            orderId = id,
            customerName = getString("customerName") ?: "",
            customerPhone = getString("phone") ?: "",
            deliveryAddress = getString("address") ?: "",
            orderType = when (getString("type")) {
                "pickup" -> "Pickup"
                "dine-in" -> "Dine-In"
                else -> "Delivery"
            },
            items = items,
            totalAmount = (getLong("total") ?: 0L).toInt(),
            deliveryFee = (getLong("deliveryFee") ?: 0L).toInt(),
            paymentMethod = paymentMethod,
            selectedBankName = getString("paymentBank"),
            screenshotUri = getString("paymentScreenshotUrl"),
            status = paymentStatusRaw.toPaymentStatus(),
            workflowStatus = (getString("status") ?: "pending").toWorkflowStatus(),
            timestamp = getTimestamp("createdAt")?.toDate()?.time ?: System.currentTimeMillis()
        )
    }
}

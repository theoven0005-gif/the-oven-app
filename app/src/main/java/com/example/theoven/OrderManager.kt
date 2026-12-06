package com.example.theoven

import android.content.Context
import org.json.JSONArray

object OrderManager {
    private const val PREFS = "orders_prefs"
    private const val KEY_ORDERS = "orders_json"

    private val orders = mutableListOf<OrderModel>()
    private var loaded = false

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        try {
            val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ORDERS, null)
            if (!json.isNullOrEmpty()) {
                val arr = JSONArray(json)
                for (i in 0 until arr.length()) {
                    orders.add(OrderModel.fromJson(arr.getJSONObject(i)))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            orders.clear()
        }
    }

    private fun persist(context: Context) {
        try {
            val arr = JSONArray()
            orders.forEach { arr.put(it.toJson()) }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ORDERS, arr.toString())
                .apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun addOrder(context: Context, order: OrderModel) {
        ensureLoaded(context)
        orders.add(0, order)
        persist(context)
    }

    fun getOrders(context: Context): List<OrderModel> {
        ensureLoaded(context)
        return orders.toList()
    }

    fun getLatestOrder(context: Context): OrderModel? {
        ensureLoaded(context)
        return orders.firstOrNull()
    }

    fun getOrderById(context: Context, orderId: String): OrderModel? {
        ensureLoaded(context)
        return orders.find { it.orderId == orderId }
    }

    fun getPendingOrders(context: Context): List<OrderModel> {
        ensureLoaded(context)
        return orders.filter { it.status == PaymentStatus.PENDING_VERIFICATION }
    }

    fun updateOrderStatus(
        context: Context,
        orderId: String,
        newStatus: PaymentStatus,
        newWorkflowStatus: String? = null
    ): OrderModel? {
        ensureLoaded(context)
        val order = orders.find { it.orderId == orderId }
        order?.status = newStatus
        if (newWorkflowStatus != null) order?.workflowStatus = newWorkflowStatus
        persist(context)
        return order
    }

    // ---------------- pending-sync outbox ----------------
    // Orders whose Firestore write failed are kept here (full order JSON) and
    // retried on next app start and after login, so a failed write never
    // silently becomes local-only forever. See
    // FirestoreOrderRepository.retryPendingSync.
    private const val PREFS_OUTBOX = "order_outbox_prefs"
    private const val KEY_PENDING_SYNC = "pending_sync_json"

    fun enqueuePendingSync(context: Context, order: OrderModel) {
        try {
            val pending = getPendingSyncOrders(context).toMutableList()
            pending.removeAll { it.orderId == order.orderId }
            pending.add(0, order)
            persistOutbox(context, pending)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getPendingSyncOrders(context: Context): List<OrderModel> {
        return try {
            val json = context.getSharedPreferences(PREFS_OUTBOX, Context.MODE_PRIVATE)
                .getString(KEY_PENDING_SYNC, null) ?: return emptyList()
            val arr = JSONArray(json)
            List(arr.length()) { OrderModel.fromJson(arr.getJSONObject(it)) }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    fun removePendingSync(context: Context, orderId: String) {
        try {
            val pending = getPendingSyncOrders(context).filter { it.orderId != orderId }
            persistOutbox(context, pending)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getPendingSyncCount(context: Context): Int = getPendingSyncOrders(context).size

    private fun persistOutbox(context: Context, orders: List<OrderModel>) {
        val arr = JSONArray()
        orders.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREFS_OUTBOX, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_SYNC, arr.toString())
            .apply()
    }
}

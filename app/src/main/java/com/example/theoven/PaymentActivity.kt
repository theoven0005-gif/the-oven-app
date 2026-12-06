package com.example.theoven

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.theoven.databinding.ActivityPaymentBinding
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class PaymentActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPaymentBinding
    private var totalAmount: Int = 0
    private var deliveryFee: Int = 0
    private var orderType: String = "Delivery"
    private var locationAddress: String = ""

    private var selectedBankName: String? = null
    private var selectedScreenshotUri: String? = null

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            // Copy into app-private storage immediately: the content URI from
            // the picker can go stale, and the order outbox may need the
            // image again much later (e.g. a sync retry on next app start).
            val storedUri = copyScreenshotToPrivateStorage(uri) ?: uri.toString()
            selectedScreenshotUri = storedUri
            binding.ivScreenshotPreview.setImageURI(uri)
            binding.ivScreenshotPreview.visibility = View.VISIBLE
            binding.layoutUploadPlaceholder.visibility = View.GONE
            binding.btnRemoveScreenshot.visibility = View.VISIBLE
            Toast.makeText(this, "Payment screenshot attached successfully!", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Copies a picked image into app-private storage (files/payment_proofs/)
     * and returns its file URI, or null if the copy failed (caller falls back
     * to the original content URI). Never throws.
     */
    private fun copyScreenshotToPrivateStorage(uri: Uri): String? {
        return try {
            val dir = File(filesDir, "payment_proofs").apply { if (!exists()) mkdirs() }
            val outFile = File(dir, "proof_${System.currentTimeMillis()}.jpg")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output -> input.copyTo(output) }
            } ?: return null
            Uri.fromFile(outFile).toString()
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Orders sync to the admin panel under the signed-in account: never
        // let an unsigned-in user reach checkout — send them to login first.
        val signedInAtStart = try {
            FirebaseHelper.isSignedIn()
        } catch (e: Exception) {
            false
        }
        if (!signedInAtStart) {
            Toast.makeText(this, "Please sign in to place an order", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, LoginActivity::class.java).apply {
                putExtra("EXTRA_AFTER_LOGIN", "cart")
            })
            finish()
            return
        }

        binding = ActivityPaymentBinding.inflate(layoutInflater)
        setContentView(binding.root)

        totalAmount = intent.getIntExtra("EXTRA_TOTAL", 0)
        deliveryFee = intent.getIntExtra("EXTRA_DELIVERY_FEE", 100)
        orderType = intent.getStringExtra("EXTRA_ORDER_TYPE") ?: "Delivery"
        locationAddress = intent.getStringExtra("EXTRA_LOCATION") ?: ""

        setupToolbar()
        setupOrderDetails()
        setupCopyButton()
        setupBankDropdown()
        setupTogglePaymentMethod()
        setupPhotoPicker()
        setupButtons()
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener { finish() }
    }

    private fun setupOrderDetails() {
        binding.tvPaymentTotal.text = "Rs. $totalAmount"
        binding.tvOrderTypeBadge.text = orderType
        val savedPhone = UserManager.getPhone(this)
        binding.tvCODPhone.text = "Contact Phone: ${savedPhone.ifEmpty { "Not set - add it in your profile" }}"
    }

    private fun setupCopyButton() {
        binding.btnCopyAccount.setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Meezan Bank Account", BankAppHelper.MERCHANT_ACCOUNT_NO)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Account Number (${BankAppHelper.MERCHANT_ACCOUNT_NO}) copied to clipboard!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupBankDropdown() {
        val bankList = BankAppHelper.getBankNamesList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, bankList)
        binding.actvBank.setAdapter(adapter)

        binding.actvBank.setOnItemClickListener { _, _, position, _ ->
            val item = bankList[position]
            if (item.startsWith("---")) {
                binding.actvBank.setText("", false)
                selectedBankName = null
                binding.btnLaunchBankApp.text = "Open Selected Bank App 📱"
            } else {
                selectedBankName = item
                binding.btnLaunchBankApp.text = "Open $item App 📱"
            }
        }
    }

    private fun setupTogglePaymentMethod() {
        binding.togglePaymentMethod.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnBankTransfer -> {
                        binding.containerBankTransfer.visibility = View.VISIBLE
                        binding.containerCOD.visibility = View.GONE
                    }
                    R.id.btnCOD -> {
                        binding.containerBankTransfer.visibility = View.GONE
                        binding.containerCOD.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun setupPhotoPicker() {
        val clickListener = View.OnClickListener {
            pickImageLauncher.launch("image/*")
        }
        binding.cardUploadScreenshot.setOnClickListener(clickListener)
        binding.layoutUploadPlaceholder.setOnClickListener(clickListener)

        binding.btnRemoveScreenshot.setOnClickListener {
            selectedScreenshotUri = null
            binding.ivScreenshotPreview.visibility = View.GONE
            binding.layoutUploadPlaceholder.visibility = View.VISIBLE
            binding.btnRemoveScreenshot.visibility = View.GONE
        }
    }

    private fun setupButtons() {
        binding.btnLaunchBankApp.setOnClickListener {
            if (selectedBankName.isNull_or_empty()) {
                Toast.makeText(this, "Please select a bank or digital wallet first", Toast.LENGTH_SHORT).show()
            } else {
                // Copy the merchant account number FIRST, so the customer can
                // paste it inside the bank app after it opens.
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("The Oven Account", BankAppHelper.MERCHANT_ACCOUNT_NO)
                )
                Toast.makeText(
                    this,
                    "Account number ${BankAppHelper.MERCHANT_ACCOUNT_NO} copied — paste it in the $selectedBankName app",
                    Toast.LENGTH_LONG
                ).show()
                BankAppHelper.launchBankApp(this, selectedBankName!!)
            }
        }

        binding.btnSubmitPayment.setOnClickListener {
            submitOrder()
        }
    }

    private fun String?.isNull_or_empty(): Boolean = this == null || this.trim().isEmpty()

    private fun submitOrder() {
        val isBankTransfer = binding.togglePaymentMethod.checkedButtonId == R.id.btnBankTransfer

        if (isBankTransfer) {
            if (selectedBankName.isNull_or_empty()) {
                Toast.makeText(this, "Please select your Bank or Digital Wallet App!", Toast.LENGTH_SHORT).show()
                return
            }
            if (selectedScreenshotUri.isNull_or_empty()) {
                Toast.makeText(this, "Please attach a screenshot proof of your payment!", Toast.LENGTH_SHORT).show()
                return
            }
        }

        // Full UUID as the order/document ID (the old 8-char prefix could collide).
        val orderId = UUID.randomUUID().toString()
        val customerName = UserManager.getName(this)
        val customerPhone = UserManager.getPhone(this)

        val newOrder = OrderModel(
            orderId = orderId,
            customerName = customerName,
            customerPhone = customerPhone,
            deliveryAddress = if (locationAddress.isNotEmpty()) locationAddress else UserManager.getAddress(this),
            orderType = orderType,
            items = CartManager.getItems(this).toList(),
            totalAmount = totalAmount,
            deliveryFee = deliveryFee,
            paymentMethod = if (isBankTransfer) PaymentMethod.BANK_TRANSFER else PaymentMethod.CASH_ON_DELIVERY,
            selectedBankName = if (isBankTransfer) selectedBankName else null,
            screenshotUri = if (isBankTransfer) selectedScreenshotUri else null,
            status = if (isBankTransfer) PaymentStatus.PENDING_VERIFICATION else PaymentStatus.COD_CONFIRMED
        )

        // Local cache first — the order is never lost, even offline.
        OrderManager.addOrder(this, newOrder)

        // Orders are tied to the signed-in account: never place one while
        // signed out — send the user to login instead of saving locally.
        val signedIn = try {
            FirebaseHelper.isSignedIn()
        } catch (e: Exception) {
            false
        }
        if (!signedIn) {
            Toast.makeText(this, "Please sign in to place an order", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, LoginActivity::class.java).apply {
                putExtra("EXTRA_AFTER_LOGIN", "cart")
            })
            return
        }

        // Cloud sync: the restaurant sees the order in the admin panel when
        // this succeeds. A failure no longer pretends success — the order is
        // kept in the retry outbox and syncs automatically later.
        binding.btnSubmitPayment.isEnabled = false
        lifecycleScope.launch {
            val result = FirestoreOrderRepository.createOrder(this@PaymentActivity, newOrder)
            binding.btnSubmitPayment.isEnabled = true
            val synced = result.isSuccess
            if (result.isFailure) {
                OrderManager.enqueuePendingSync(this@PaymentActivity, newOrder)
                Toast.makeText(
                    this@PaymentActivity,
                    "Order saved on this device — not synced yet. It will retry automatically.",
                    Toast.LENGTH_LONG
                ).show()
            }
            finishOrder(isBankTransfer, orderId, synced)
        }
    }

    private fun finishOrder(isBankTransfer: Boolean, orderId: String, synced: Boolean = true) {
        NotificationHelper.showPaymentNotification(this, OrderManager.getOrderById(this, orderId)
            ?: return)

        CartManager.clearCart(this)

        val intent = Intent(this, OrderSuccessActivity::class.java).apply {
            putExtra("EXTRA_ORDER_ID", orderId)
            putExtra("EXTRA_IS_COD", !isBankTransfer)
            putExtra("EXTRA_NOT_SYNCED", !synced)
        }
        startActivity(intent)
        finish()
    }
}

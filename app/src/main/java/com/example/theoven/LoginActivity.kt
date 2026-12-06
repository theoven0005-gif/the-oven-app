package com.example.theoven

import android.content.Intent
import android.os.Bundle
import android.util.Patterns
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.theoven.databinding.ActivityLoginBinding
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuthException
import kotlinx.coroutines.launch

/**
 * Real Firebase email/password login + registration.
 *
 * There is NO demo/offline login here on purpose: orders sync to the admin
 * panel under the signed-in account, so an order placed while signed out
 * could never appear in the panel. Login failures never fall back to
 * creating an account (a wrong password must never silently register a
 * second account) and never fall back to an offline session.
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private var isRegisterMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // A real Firebase session skips login.
        val alreadySignedIn = try {
            FirebaseHelper.isSignedIn()
        } catch (e: Exception) {
            false
        }
        if (alreadySignedIn) {
            goToNext()
            return
        }

        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnLogin.setOnClickListener {
            if (isRegisterMode) attemptRegister() else attemptFirebaseLogin()
        }
        binding.tvToggleMode.setOnClickListener { setRegisterMode(!isRegisterMode) }
        setRegisterMode(false)
    }

    private fun setRegisterMode(register: Boolean) {
        isRegisterMode = register
        binding.tilName.visibility = if (register) View.VISIBLE else View.GONE
        binding.tilConfirmPassword.visibility = if (register) View.VISIBLE else View.GONE
        binding.tilPhone.visibility = if (register) View.VISIBLE else View.GONE
        binding.btnLogin.text = if (register) "Create Account" else "Login"
        binding.tvLoginTitle.text = if (register) "Create Account" else "Welcome Back"
        binding.tvLoginSubtitle.text = if (register) {
            "Create your account to order from The Oven"
        } else {
            "Sign in to continue your food journey"
        }
        binding.tvToggleMode.text = if (register) {
            "Already have an account? Sign in"
        } else {
            "Don't have an account? Create one"
        }
    }

    // ---------------- login ----------------

    private fun attemptFirebaseLogin() {
        val email = binding.etEmail.text.toString().trim()
        val password = binding.etPassword.text.toString()

        if (!Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
            binding.etEmail.error = "Enter a valid email"
            return
        }
        if (password.isEmpty()) {
            binding.etPassword.error = "Enter your password"
            return
        }

        setBusy(true)
        FirebaseHelper.auth.signInWithEmailAndPassword(email, password)
            .addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    onFirebaseAuthSuccess(email)
                } else {
                    setBusy(false)
                    when (val e = task.exception) {
                        is FirebaseNetworkException ->
                            Toast.makeText(
                                this,
                                "No connection — check your internet and try again",
                                Toast.LENGTH_LONG
                            ).show()
                        is FirebaseAuthException -> when (e.errorCode) {
                            "ERROR_WRONG_PASSWORD" -> {
                                binding.etPassword.error = "Wrong password"
                                Toast.makeText(
                                    this,
                                    "Wrong password — please try again",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            "ERROR_USER_NOT_FOUND" -> {
                                Toast.makeText(
                                    this,
                                    "No account with this email — please create one",
                                    Toast.LENGTH_LONG
                                ).show()
                                setRegisterMode(true)
                            }
                            "ERROR_USER_DISABLED" ->
                                Toast.makeText(
                                    this,
                                    "This account has been disabled",
                                    Toast.LENGTH_LONG
                                ).show()
                            "ERROR_INVALID_EMAIL" ->
                                binding.etEmail.error = "Enter a valid email"
                            else -> Toast.makeText(
                                this,
                                "Login failed: ${e.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        else -> Toast.makeText(
                            this,
                            "Login failed: ${task.exception?.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
    }

    // ---------------- register ----------------

    private fun attemptRegister() {
        val name = binding.etName.text.toString().trim()
        val phone = binding.etPhone.text.toString().trim()
        val email = binding.etEmail.text.toString().trim()
        val password = binding.etPassword.text.toString()
        val confirm = binding.etConfirmPassword.text.toString()

        if (name.isEmpty()) {
            binding.etName.error = "Enter your name"
            return
        }
        if (phone.isEmpty() || !phone.all { it.isDigit() } || phone.length < 10) {
            binding.etPhone.error = "Enter a valid phone number"
            return
        }
        if (!Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
            binding.etEmail.error = "Enter a valid email"
            return
        }
        if (password.length < 6) {
            binding.etPassword.error = "Minimum 6 characters"
            return
        }
        if (password != confirm) {
            binding.etConfirmPassword.error = "Passwords do not match"
            return
        }

        setBusy(true)
        FirebaseHelper.auth.createUserWithEmailAndPassword(email, password)
            .addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    // Send the verification email; the account is usable right away.
                    try {
                        FirebaseHelper.auth.currentUser?.sendEmailVerification()
                            ?.addOnFailureListener { it.printStackTrace() }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    // users/{uid} = { name, email, phone, createdAt }
                    try {
                        FirebaseHelper.ensureUserDocument(name, email, phone)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    UserManager.saveUser(this, name, phone, email, UserManager.getAddress(this))
                    UserManager.setLoggedIn(this, true)
                    try {
                        FCMTokenManager.refreshAndSave()
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    setBusy(false)
                    Toast.makeText(
                        this,
                        "Account created! A verification email was sent to $email",
                        Toast.LENGTH_LONG
                    ).show()
                    retryPendingOrders()
                    goToNext()
                } else {
                    setBusy(false)
                    when (val e = task.exception) {
                        is FirebaseNetworkException ->
                            Toast.makeText(
                                this,
                                "No connection — check your internet and try again",
                                Toast.LENGTH_LONG
                            ).show()
                        is FirebaseAuthException -> when (e.errorCode) {
                            "ERROR_EMAIL_ALREADY_IN_USE" -> {
                                Toast.makeText(
                                    this,
                                    "This email is already registered — please sign in",
                                    Toast.LENGTH_LONG
                                ).show()
                                setRegisterMode(false)
                            }
                            "ERROR_WEAK_PASSWORD" ->
                                binding.etPassword.error = "Password must be at least 6 characters"
                            "ERROR_INVALID_EMAIL" ->
                                binding.etEmail.error = "Enter a valid email"
                            else -> Toast.makeText(
                                this,
                                "Couldn't create account: ${e.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        else -> Toast.makeText(
                            this,
                            "Couldn't create account: ${task.exception?.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
    }

    // ---------------- after a successful sign-in ----------------

    private fun onFirebaseAuthSuccess(email: String) {
        val uid = FirebaseHelper.currentUid
        if (uid == null) {
            setBusy(false)
            goToNext()
            return
        }
        // Load the real profile from users/{uid} so the name/phone shown in
        // the app (and on orders) match what was registered.
        FirebaseHelper.firestore.collection("users").document(uid).get()
            .addOnCompleteListener { task ->
                val doc = if (task.isSuccessful) task.result else null
                val name = doc?.getString("name")?.takeIf { it.isNotBlank() }
                    ?: UserManager.getName(this).takeIf { it != "Valued Customer" }
                    ?: email.substringBefore("@")
                val phone = doc?.getString("phone")?.takeIf { it.isNotBlank() }
                    ?: UserManager.getPhone(this)
                if (phone.isNotEmpty()) UserManager.savePhone(this, phone)
                UserManager.saveUser(this, name, phone, email, UserManager.getAddress(this))
                UserManager.setLoggedIn(this, true)
                // Backfill the profile doc if it was never written (older accounts).
                if (doc == null || !doc.exists()) {
                    try {
                        FirebaseHelper.ensureUserDocument(name, email, phone)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
                try {
                    FCMTokenManager.refreshAndSave()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                setBusy(false)
                retryPendingOrders()
                goToNext()
            }
    }

    /** After a successful sign-in, retry any orders that failed to sync earlier. */
    private fun retryPendingOrders() {
        lifecycleScope.launch {
            try {
                val synced = FirestoreOrderRepository.retryPendingSync(applicationContext)
                if (synced > 0) {
                    Toast.makeText(
                        this@LoginActivity,
                        "$synced order(s) synced to the restaurant",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        binding.btnLogin.isEnabled = !busy
        binding.tvToggleMode.isEnabled = !busy
        binding.progressLogin.visibility = if (busy) View.VISIBLE else View.GONE
    }

    /** Home, or back to the cart when the user came from checkout. */
    private fun goToNext() {
        val target =
            if (intent.getStringExtra("EXTRA_AFTER_LOGIN") == "cart") CartActivity::class.java
            else HomeActivity::class.java
        startActivity(Intent(this, target))
        finish()
    }
}

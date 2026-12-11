package com.example.autonumberchecker.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.autonumberchecker.data.NumberQueueManager
import com.example.autonumberchecker.data.NumberStatus
import com.example.autonumberchecker.data.PhoneItem
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

class AutoScreenService : AccessibilityService() {

    companion object {
        var instance: AutoScreenService? = null
            private set
    }

    private enum class StepState {
        IDLE,
        WAITING_FOR_PHONE_SCREEN,
        INPUTTING_NUMBER,
        PROCEEDING_TO_OTP,
        AT_OTP_SCREEN
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val isActionLocked = AtomicBoolean(false)
    private var currentStep = StepState.IDLE
    private var activePhoneItem: PhoneItem? = null
    private var otpWatchJob: Job? = null
    private var screenPollerJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        serviceScope.cancel()
        return super.onUnbind(intent)
    }

    fun startAutomationCycle() {
        otpWatchJob?.cancel()
        screenPollerJob?.cancel()
        isActionLocked.set(false)
        currentStep = StepState.WAITING_FOR_PHONE_SCREEN
        activePhoneItem = null

        screenPollerJob = serviceScope.launch {
            while (isActive && NumberQueueManager.state.value.isRunning) {
                evaluateAllWindows()
                delay(550L)
            }
        }
    }

    fun stopAutomationCycle() {
        otpWatchJob?.cancel()
        screenPollerJob?.cancel()
        currentStep = StepState.IDLE
        isActionLocked.set(false)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!NumberQueueManager.state.value.isRunning) return
        if (event.packageName?.toString() == packageName) return

        evaluateAllWindows()
    }

    override fun onInterrupt() {
        stopAutomationCycle()
    }

    private fun syncClipboardForGboard(number: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("gboard_phone_number", number))
    }

    private fun getAllAppRoots(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() != packageName &&
            active.packageName?.toString() != "com.android.systemui"
        ) {
            result.add(active)
        }
        for (window in windows) {
            val root = window.root ?: continue
            val pkg = root.packageName?.toString() ?: continue
            if (pkg != packageName && pkg != "com.android.systemui") {
                if (result.none { it == root }) {
                    result.add(root)
                }
            }
        }
        return result
    }

    private fun getSystemUiRoots(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        for (window in windows) {
            val root = window.root ?: continue
            if (root.packageName?.toString() == "com.android.systemui") {
                result.add(root)
            }
        }
        return result
    }

    private fun findNodeAcrossAllWindows(keywords: List<String>, exactMatch: Boolean = false): AccessibilityNodeInfo? {
        for (root in getAllAppRoots()) {
            val found = findNodeByText(root, keywords, exactMatch)
            if (found != null) return found
        }
        return null
    }

    private fun hasTextAcrossAllWindows(keywords: List<String>): Boolean {
        return findNodeAcrossAllWindows(keywords, exactMatch = false) != null
    }

    private fun findAnyNotificationNode(): AccessibilityNodeInfo? {
        val notifKeywords = listOf(
            "Nomor belum diverifikasi",
            "Ketuk untuk memverifikasi",
            "Number not verified",
            "Login tidak tersedia untuk saat ini",
            "Login tidak tersedia",
            "WhatsApp"
        )
        for (root in getSystemUiRoots()) {
            val specific = findNodeByText(root, notifKeywords, exactMatch = false)
            if (specific != null) return specific
        }
        for (root in getAllAppRoots()) {
            val inAppNotif = findNodeByText(
                root,
                listOf("Nomor belum diverifikasi", "Ketuk untuk memverifikasi", "Number not verified"),
                exactMatch = false
            )
            if (inAppNotif != null) return inAppNotif
        }
        return null
    }

    private fun evaluateAllWindows() {
        if (!NumberQueueManager.state.value.isRunning) return
        if (isActionLocked.get()) return

        val appRoots = getAllAppRoots()
        if (appRoots.isEmpty()) {
            NumberQueueManager.updateStatusMessage("Mencari layar WA...")
            return
        }

        val delayMs = NumberQueueManager.state.value.actionDelayMillis

        val notifNode = findAnyNotificationNode()
        if (notifNode != null) {
            executeLockedAction(delayMs) {
                NumberQueueManager.updateStatusMessage("Ketuk notifikasi...")
                clickNodeOrTap(notifNode)
                if (activePhoneItem != null && currentStep == StepState.AT_OTP_SCREEN) {
                    advanceToNextNumber("Notifikasi diketuk")
                } else {
                    currentStep = StepState.WAITING_FOR_PHONE_SCREEN
                }
            }
            return
        }

        val isOtpBoxScreen = hasTextAcrossAllWindows(
            listOf(
                "Masukkan kode", "Enter the code",
                "Kode 6 digit", "6-digit code",
                "Kirim ulang SMS", "Resend SMS",
                "Tidak menerima kode", "Didn't receive a code"
            )
        )
        if (isOtpBoxScreen) {
            if (currentStep != StepState.AT_OTP_SCREEN) {
                currentStep = StepState.AT_OTP_SCREEN
                NumberQueueManager.updateStatusMessage("Di kotak OTP (cek 3-5d)...")
                startOtpCheckWindow()
            }
            return
        }

        val otherNumberBtn = findNodeAcrossAllWindows(
            listOf("Masukkan nomor lain", "Enter another number", "Gunakan nomor lain")
        )
        if (hasTextAcrossAllWindows(listOf("Lanjutkan dengan", "Continue with")) && otherNumberBtn != null) {
            executeLockedAction(delayMs) {
                NumberQueueManager.updateStatusMessage("Pilih nomor lain...")
                clickNodeOrTap(otherNumberBtn)
                currentStep = StepState.WAITING_FOR_PHONE_SCREEN
            }
            return
        }

        val isConfirmPopup = hasTextAcrossAllWindows(
            listOf(
                "Apakah ini nomor yang benar",
                "Apakah nomor ini benar",
                "Is this the correct number",
                "Kami akan memverifikasi",
                "We will be verifying"
            )
        )
        if (isConfirmPopup) {
            val confirmBtn = findNodeAcrossAllWindows(listOf("Ya", "Yes", "Oke", "OK"), exactMatch = true)
                ?: findNodeAcrossAllWindows(listOf("Ya", "Yes", "Oke", "OK"))
            if (confirmBtn != null) {
                executeLockedAction(350L) {
                    NumberQueueManager.updateStatusMessage("Konfirmasi nomor...")
                    clickNodeOrTap(confirmBtn)
                    currentStep = StepState.PROCEEDING_TO_OTP
                }
                return
            }
        }

        val smsOptionNode = findNodeAcrossAllWindows(listOf("Terima SMS", "Receive SMS"))
        val isChooseMethodSheet = smsOptionNode != null ||
                hasTextAcrossAllWindows(listOf("Pilih cara memverifikasi", "Choose a way to verify"))

        if (isChooseMethodSheet) {
            executeLockedAction(delayMs) {
                if (smsOptionNode != null) {
                    NumberQueueManager.updateStatusMessage("Pilih Terima SMS...")
                    clickNodeOrTap(smsOptionNode)
                    delay(600L)
                }
                val lanjutBtn = findNodeAcrossAllWindows(listOf("Lanjut", "Continue", "Next"), exactMatch = true)
                    ?: findNodeAcrossAllWindows(listOf("Lanjut", "Continue", "Next"))
                if (lanjutBtn != null) {
                    NumberQueueManager.updateStatusMessage("Ketuk Lanjut...")
                    clickNodeOrTap(lanjutBtn)
                }
                currentStep = StepState.PROCEEDING_TO_OTP
            }
            return
        }

        val isPhoneScreenTitle = hasTextAcrossAllWindows(listOf("Masukkan nomor telepon", "Enter your phone number"))
        val verifyAnotherWayBtn = findNodeAcrossAllWindows(
            listOf("Verifikasi dengan cara lain", "Verify another way", "Try another way")
        )
        if (!isPhoneScreenTitle && verifyAnotherWayBtn != null) {
            executeLockedAction(delayMs) {
                NumberQueueManager.updateStatusMessage("Ketuk verifikasi lain...")
                clickNodeOrTap(verifyAnotherWayBtn)
                currentStep = StepState.PROCEEDING_TO_OTP
            }
            return
        }

        if (!isPhoneScreenTitle) {
            val enterBtn = findNodeAcrossAllWindows(
                listOf("Setuju dan lanjutkan", "Agree and continue", "Lanjut", "Berikutnya", "Ya", "Oke", "OK")
            )
            if (enterBtn != null) {
                executeLockedAction(delayMs) {
                    NumberQueueManager.updateStatusMessage("Masuk ke layar nomor...")
                    clickNodeOrTap(enterBtn)
                    currentStep = StepState.WAITING_FOR_PHONE_SCREEN
                }
                return
            }
        }

        if (isPhoneScreenTitle) {
            var phoneEditText: AccessibilityNodeInfo? = null
            for (r in appRoots) {
                phoneEditText = findPhoneEditText(r)
                if (phoneEditText != null) break
            }
            val nextBtn = findNodeAcrossAllWindows(listOf("Berikutnya", "Lanjut", "Next"), exactMatch = true)
                ?: findNodeAcrossAllWindows(listOf("Berikutnya", "Lanjut", "Next"))

            if (phoneEditText != null && nextBtn != null) {
                executeLockedAction(delayMs) {
                    if (activePhoneItem != null && currentStep != StepState.INPUTTING_NUMBER) {
                        NumberQueueManager.markCurrentAs(NumberStatus.SKIPPED, "Ganti nomor berikut")
                        activePhoneItem = null
                    }

                    val item = activePhoneItem ?: NumberQueueManager.acquireNextPending()
                    if (item == null) {
                        NumberQueueManager.setRunning(false, "Selesai (Antrean habis)")
                        currentStep = StepState.IDLE
                        return@executeLockedAction
                    }

                    activePhoneItem = item
                    currentStep = StepState.INPUTTING_NUMBER
                    syncClipboardForGboard(item.cleanNumber)
                    NumberQueueManager.updateStatusMessage("Ketik ${item.cleanNumber}...")

                    inputSingleFieldClean(phoneEditText, item.cleanNumber)
                    delay(delayMs)

                    val freshNextBtn = findNodeAcrossAllWindows(listOf("Berikutnya", "Lanjut", "Next"), exactMatch = true)
                        ?: nextBtn
                    clickNodeOrTap(freshNextBtn)

                    currentStep = StepState.PROCEEDING_TO_OTP
                }
            }
        }
    }

    private fun startOtpCheckWindow() {
        otpWatchJob?.cancel()
        otpWatchJob = serviceScope.launch {
            for (sec in 4 downTo 1) {
                if (!NumberQueueManager.state.value.isRunning) return@launch
                NumberQueueManager.updateStatusMessage("Cek notifikasi OTP (${sec}d)...")
                val notif = findAnyNotificationNode()
                if (notif != null) {
                    clickNodeOrTap(notif)
                }
                delay(1000L)
            }
            if (NumberQueueManager.state.value.isRunning) {
                evaluateAllWindows()
            }
        }
    }

    private suspend fun advanceToNextNumber(reason: String) {
        otpWatchJob?.cancel()
        NumberQueueManager.markCurrentAs(NumberStatus.SKIPPED, reason)
        activePhoneItem = null

        val nextPending = NumberQueueManager.state.value.items.firstOrNull { it.status == NumberStatus.PENDING }
        if (nextPending != null) {
            syncClipboardForGboard(nextPending.cleanNumber)
        } else {
            NumberQueueManager.setRunning(false, "Selesai (Antrean habis)")
            currentStep = StepState.IDLE
            return
        }

        currentStep = StepState.WAITING_FOR_PHONE_SCREEN
        delay(NumberQueueManager.state.value.actionDelayMillis)
        evaluateAllWindows()
    }

    private fun executeLockedAction(delayMs: Long, block: suspend () -> Unit) {
        if (!isActionLocked.compareAndSet(false, true)) return
        serviceScope.launch {
            try {
                delay(delayMs)
                if (NumberQueueManager.state.value.isRunning) {
                    block()
                }
            } finally {
                isActionLocked.set(false)
            }
        }
    }

    private fun findPhoneEditText(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val editTexts = mutableListOf<AccessibilityNodeInfo>()

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val className = node.className?.toString() ?: ""
            if (node.isVisibleToUser && (className.contains("EditText") || node.isEditable)) {
                val txt = node.text?.toString()?.lowercase() ?: ""
                if (!txt.contains("indonesia")) {
                    editTexts.add(node)
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        if (editTexts.isEmpty()) return null

        return editTexts.maxByOrNull { node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            rect.width()
        }
    }

    private suspend fun inputSingleFieldClean(node: AccessibilityNodeInfo, number: String) {
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        delay(180L)

        val clearArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
        delay(120L)

        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, number)
        }
        val setSuccess = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        delay(250L)

        node.refresh()
        val currentDigits = node.text?.toString()?.replace(Regex("[^0-9]"), "") ?: ""
        val digitsWithoutPrefix = currentDigits.removePrefix("62")

        if (!setSuccess || digitsWithoutPrefix.isEmpty()) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("phone_number", number)
            clipboard.setPrimaryClip(clip)
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
    }

    private fun findNodeByText(
        root: AccessibilityNodeInfo,
        keywords: List<String>,
        exactMatch: Boolean = false
    ): AccessibilityNodeInfo? {
        for (keyword in keywords) {
            val matches = root.findAccessibilityNodeInfosByText(keyword)
            if (!matches.isNullOrEmpty()) {
                for (match in matches) {
                    if (!match.isVisibleToUser) continue
                    if (exactMatch) {
                        val nodeTxt = match.text?.toString()?.trim() ?: ""
                        if (nodeTxt.equals(keyword, ignoreCase = true)) return match
                    } else {
                        return match
                    }
                }
            }
        }
        return null
    }

    private fun clickNodeOrTap(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) {
                val clicked = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) return true
            }
            current = current.parent
        }

        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            val path = Path().apply {
                moveTo(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            return dispatchGesture(gesture, null, null)
        }
        return false
    }
}

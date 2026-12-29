package com.p2pscreen.app.ui

import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.p2pscreen.app.BuildConfig
import com.p2pscreen.app.R
import com.p2pscreen.app.databinding.P2psActivityMainBinding
import com.p2pscreen.app.debug.LoopbackHost
import com.p2pscreen.app.session.SessionManager
import com.p2pscreen.app.settings.AppSettings
import com.p2pscreen.app.settings.RecentTarget
import com.p2pscreen.core.protocol.ConnectTarget
import com.p2pscreen.core.protocol.ConnectTargetException
import com.p2pscreen.core.protocol.ConnectTargetParser
import com.p2pscreen.core.protocol.CleartextUse
import com.p2pscreen.core.protocol.PairCooldown
import com.p2pscreen.core.protocol.PairingCode
import com.p2pscreen.core.protocol.SessionPhase

/**
 * 连接页：扫描二维码（或手动输入地址）→ 发起会话 → 打开控制界面。
 *
 * 相机权限只在用户点「扫描二维码」时申请；拒绝后仍然可以手动输入，不影响使用。
 *
 * 移植改动：作为 Pixie APP「远程办公」的入口，由 PixieBridge 带着 [EXTRA_FROM_PIXIE] 启动（不再是 launcher）。
 * 从这里打开过控制界面、回来时连接又已经结束（断开/关闭），就直接 finish 回到 Pixie 的对话页；
 * 连接还在（切后台保持）时照常显示「回到控制界面」的横幅。
 */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: P2psActivityMainBinding

    /** 从 Pixie APP 的桥进来；原生独立包（原工程）没有这个标记，行为不变。 */
    private val fromPixie: Boolean get() = intent.getBooleanExtra(EXTRA_FROM_PIXIE, false)

    /** 这个界面打开过控制界面：回来的路上连接已结束才自动 finish，第一次进来（还没连过）不跳。 */
    private var openedRemote = false

    /** 地址框的组字观察者：记「组字还在吗、组字什么时候结束」，回车守卫用（故事 G）。 */
    private val addressImeTracker = ImeCompositionTracker()

    private val settings: AppSettings get() = com.p2pscreen.app.App.settings

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        onScanned(contents)
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startScan() else showError(getString(R.string.main_error_no_camera))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 已经有会话在跑（例如从桌面图标回来）：直接回到控制界面。
        // 从控制界面按返回键回到这里时不跳转：那时这个界面还在，或者带着保存的状态被重建。
        if (savedInstanceState == null && SessionManager.isActive()) {
            startActivity(Intent(this, RemoteActivity::class.java))
            finish()
            return
        }
        // 上一次会话已经结束、界面也关掉了：释放它。
        SessionManager.clearFinished()
        binding = P2psActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 带着测试开关的调试包（控制界面不设 FLAG_SECURE）在这里也标明是测试包，见 android/app/build.gradle.kts。
        if (BuildConfig.ALLOW_SCREENSHOTS) binding.toolbar.title = getString(R.string.app_name_test)
        binding.scanButton.setOnClickListener { onScanClicked() }
        binding.pasteButton.setOnClickListener { onPasteClicked() }
        binding.connectButton.setOnClickListener { onConnectClicked() }
        binding.settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.sessionBanner.setOnClickListener { startActivity(Intent(this, RemoteActivity::class.java)) }
        binding.addressInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                // 输入法转发来的「前往」先过组字守卫（故事 G）：组字还在、或刚结束 150 毫秒内的不连接。
                // event==null 是输入法动作键（performEditorAction）；「是不是输入法来的」认一样就行：
                // 带 FLAG_EDITOR_ACTION / FLAG_SOFT_KEYBOARD，或者设备号是虚拟键盘——有的输入法自己 new 事件
                // 再 sendKeyEvent，不带标记但设备号仍是虚拟键盘。物理键盘设备号不是它，照旧连接。
                val fromIme = event == null ||
                    (event.flags and (KeyEvent.FLAG_EDITOR_ACTION or KeyEvent.FLAG_SOFT_KEYBOARD)) != 0 ||
                    event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD
                if (fromIme && addressImeTracker.shouldBlockImeEnter()) return@setOnEditorActionListener true
                onConnectClicked()
                true
            } else {
                false
            }
        }
        // 改了地址，上一条提示就不再适用。
        binding.addressInput.doAfterTextChanged { clearMessage() }
        // 同一次变化也喂给组字观察者（要 Editable 里的 span，见 ImeCompositionTracker）。
        binding.addressInput.doAfterTextChanged { addressImeTracker.afterTextChanged(binding.addressInput.text) }
        if (LoopbackHost.isAvailable()) {
            binding.loopbackButton.visibility = View.VISIBLE
            // 点一下：地址里带令牌，自动配对。长按：不带令牌，走输入配对码的流程（配对码 123456）。
            binding.loopbackButton.setOnClickListener { openLoopback(withToken = true) }
            binding.loopbackButton.setOnLongClickListener {
                openLoopback(withToken = false)
                true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从 Pixie 进来、开过控制界面、回来时连接已经结束：直接回宿主（对话页），不再停在连接页。
        if (fromPixie && openedRemote && !SessionManager.isActive()) {
            finish()
            return
        }
        renderRecent()
        renderSessionBanner()
    }

    /** 后台还有个会话（设置为切后台保持连接时）：在页首给一个回到控制界面的入口。 */
    private fun renderSessionBanner() {
        val controller = SessionManager.current.value ?: run {
            binding.sessionBanner.visibility = View.GONE
            return
        }
        val active = controller.state.value.phase != SessionPhase.ENDED
        binding.sessionBanner.visibility = if (active) View.VISIBLE else View.GONE
        if (!active) return
        binding.sessionBanner.text = if (controller.state.value.paired) {
            getString(R.string.main_session_active, controller.target.displayName)
        } else {
            getString(R.string.main_session_connecting)
        }
    }

    // ------------------------------------------------------------------ 扫码 / 粘贴

    private fun onScanClicked() {
        val permission = android.Manifest.permission.CAMERA
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            startScan()
        } else {
            cameraPermission.launch(permission)
        }
    }

    private fun startScan() {
        scanLauncher.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt(getString(R.string.main_scan_prompt))
                .setBeepEnabled(false)
                .setOrientationLocked(false),
        )
    }

    private fun onScanned(text: String) {
        val target = parse(text, showError = false)
        if (target == null) {
            // 扫到的不是配对地址（或者不完整）：填进输入框让用户检查、补全。
            binding.addressInput.setText(text)
            showError(getString(R.string.main_error_not_pair_url))
            return
        }
        openSession(target, null)
    }

    private fun onPasteClicked() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return showError(getString(R.string.main_error_clip_empty))
        binding.addressInput.setText(text)
        val target = parse(text, showError = true) ?: return
        openSession(target, null)
    }

    // ------------------------------------------------------------------ 连接

    /**
     * 解析地址。房间 ID、访客凭据优先用地址里的 `r`、`g`，地址里没有（手动输入信令地址时）才用输入框里的。
     * 扫码和粘贴走的是同一个解析：二维码里已经有完整的房间 ID 和访客凭据，输入框里填了什么都不会覆盖它。
     */
    private fun parse(text: String, showError: Boolean): ConnectTarget? {
        val room = binding.roomInput.text?.toString()?.trim().orEmpty()
        val guest = binding.guestInput.text?.toString()?.trim().orEmpty()
        return try {
            ConnectTargetParser.parse(
                text,
                room = room.ifEmpty { null },
                deviceName = settings.deviceName,
                guest = guest.ifEmpty { null },
            )
        } catch (e: ConnectTargetException) {
            if (showError) showError(SessionTexts.connectTargetError(this, e))
            null
        }
    }

    private fun onConnectClicked() {
        val address = binding.addressInput.text?.toString()?.trim().orEmpty()
        if (address.isEmpty()) return showError(getString(R.string.main_error_address_empty))
        val target = parse(address, showError = true) ?: return
        val codeText = binding.codeInput.text?.toString()?.trim().orEmpty()
        val code = if (codeText.isEmpty()) {
            null
        } else {
            PairingCode.normalize(codeText) ?: return showError(getString(R.string.main_error_pair_code))
        }
        openSession(target, code)
    }

    /**
     * 发起会话的四条路——手动输入、扫码、粘贴、最近连接——都经过这里。明文地址的检查也放在这里：
     * 扫到的、粘贴来的、以前连过的地址同样可能是公网的明文地址，不能只在手动点「连接」这一条路上查。
     */
    private fun openSession(target: ConnectTarget, pairingCode: String?) {
        when (ConnectTargetParser.cleartextUse(target)) {
            CleartextUse.ALLOWED -> startSession(target, pairingCode)
            CleartextUse.REFUSED_PUBLIC_ADDRESS ->
                showError(getString(R.string.main_error_cleartext_wan))
            CleartextUse.CONFIRM_HOSTNAME ->
                MaterialAlertDialogBuilder(this)
                    .setTitle(SessionTexts.cleartextHostnameTitle(this))
                    .setMessage(SessionTexts.cleartextHostnameWarning(this, target.hostPort))
                    .setPositiveButton(getString(R.string.main_cleartext_proceed)) { _, _ -> startSession(target, pairingCode) }
                    .setNegativeButton(getString(R.string.common_cancel), null)
                    .show()
        }
    }

    private fun startSession(target: ConnectTarget, pairingCode: String?) {
        val refused = SessionManager.connect(this, target, pairingCode)
        if (refused != null) {
            showError(refusalText(refused) { SessionTexts.cooldown(this, it, target) })
            return
        }
        // 不把配对码留在输入框里。
        binding.codeInput.text?.clear()
        openRemoteScreen()
    }

    private fun openLoopback(withToken: Boolean) {
        val refused = LoopbackHost.connect(this, withToken)
        if (refused != null) {
            showError(refusalText(refused) { SessionTexts.cooldownWithBypass(this, it, getString(R.string.main_loopback_bypass_hint)) })
            return
        }
        openRemoteScreen()
    }

    private fun openRemoteScreen() {
        clearMessage()
        openedRemote = true
        startActivity(Intent(this, RemoteActivity::class.java))
    }

    /** 连接没有发起的原因。[cooldownText] 写冷却的说明：冷却是哪一种、还要等多久，由调用方按连接的方式来写。 */
    private fun refusalText(refused: SessionManager.Refused, cooldownText: (PairCooldown) -> String): String = when (refused) {
        SessionManager.Refused.Busy -> getString(R.string.main_refused_busy)
        is SessionManager.Refused.CoolingDown -> cooldownText(refused.cooldown)
    }

    // ------------------------------------------------------------------ 最近连接

    private fun renderRecent() {
        val box = binding.recentList
        box.removeAllViews()
        val recent = settings.recentTargets
        binding.recentTitle.visibility = if (recent.isEmpty()) View.GONE else View.VISIBLE
        for (target in recent) box.addView(buildRecentRow(target))
    }

    private fun buildRecentRow(target: RecentTarget): View {
        val row = LayoutInflater.from(this).inflate(R.layout.p2ps_item_recent, binding.recentList, false)
        val name = row.findViewById<TextView>(R.id.recent_name)
        val detail = row.findViewById<TextView>(R.id.recent_detail)
        val address = row.findViewById<TextView>(R.id.recent_address)
        name.text = target.name.ifEmpty { getString(R.string.main_device_unnamed) }
        detail.text = getString(R.string.main_recent_room, target.room)
        address.text = target.address

        fun reconnect() {
            val parsed = try {
                ConnectTargetParser.parse(target.address, room = target.room, deviceName = settings.deviceName, guest = target.guest)
            } catch (e: ConnectTargetException) {
                showError(SessionTexts.connectTargetError(this, e))
                return
            }
            // 历史记录里不保存配对码和令牌：连上之后会要求输入电脑屏幕上显示的配对码。
            // 跨网络的访客凭据留着：没有它连信令服务都进不去。
            openSession(parsed, null)
        }

        row.setOnClickListener { reconnect() }
        // 长按删除这条记录。
        row.setOnLongClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.main_recent_delete_confirm))
                .setMessage(target.address)
                .setPositiveButton(getString(R.string.main_delete)) { _, _ ->
                    settings.removeRecentTarget(target)
                    renderRecent()
                }
                .setNegativeButton(getString(R.string.common_cancel), null)
                .show()
            true
        }
        return row
    }

    /**
     * 连接页的提示，写在「连接」按钮下面，一直留到用户改了地址或者发起了新的连接。
     * 这里出现的说明常常有好几句（例如还要等多久、期间有什么办法不受影响），一闪而过的 Toast 看不完。
     */
    private fun showError(message: String) {
        binding.mainMessage.text = message
        binding.mainMessage.visibility = View.VISIBLE
    }

    private fun clearMessage() {
        binding.mainMessage.visibility = View.GONE
    }

    companion object {
        /** PixieBridge 启动本界面时带的标记：会话结束后自动回宿主（对话页）。 */
        const val EXTRA_FROM_PIXIE = "com.pixie.app.FROM_PIXIE"

    }
}

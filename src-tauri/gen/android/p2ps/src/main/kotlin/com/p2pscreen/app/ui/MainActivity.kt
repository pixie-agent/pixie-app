package com.p2pscreen.app.ui

import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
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

    private val settings: AppSettings get() = com.p2pscreen.app.App.settings

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        onScanned(contents)
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startScan() else showError("没有相机权限，无法扫码。可以手动输入电脑端显示的配对地址和配对码。")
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
        binding.addressInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                onConnectClicked()
                true
            } else {
                false
            }
        }
        // 改了地址，上一条提示就不再适用。
        binding.addressInput.doAfterTextChanged { clearMessage() }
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
                .setPrompt("对准电脑屏幕上的二维码")
                .setBeepEnabled(false)
                .setOrientationLocked(false),
        )
    }

    private fun onScanned(text: String) {
        val target = parse(text, showError = false)
        if (target == null) {
            // 扫到的不是配对地址（或者不完整）：填进输入框让用户检查、补全。
            binding.addressInput.setText(text)
            showError("扫到的内容不是配对地址。请手动输入，或扫描电脑端显示的二维码。")
            return
        }
        openSession(target, null)
    }

    private fun onPasteClicked() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return showError("剪贴板里没有文字。")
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
            if (showError) showError(e.message ?: "地址格式不对。")
            null
        }
    }

    private fun onConnectClicked() {
        val address = binding.addressInput.text?.toString()?.trim().orEmpty()
        if (address.isEmpty()) return showError("请扫描二维码，或输入电脑端显示的信令地址。")
        val target = parse(address, showError = true) ?: return
        val codeText = binding.codeInput.text?.toString()?.trim().orEmpty()
        val code = if (codeText.isEmpty()) {
            null
        } else {
            PairingCode.normalize(codeText) ?: return showError("配对码是 6 位数字。")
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
                showError("明文连接只能用于局域网地址。跨网络请使用 https:// 开头的配对地址。")
            CleartextUse.CONFIRM_HOSTNAME ->
                MaterialAlertDialogBuilder(this)
                    .setTitle(SessionTexts.CLEARTEXT_HOSTNAME_TITLE)
                    .setMessage(SessionTexts.cleartextHostnameWarning(target.hostPort))
                    .setPositiveButton("仍然连接") { _, _ -> startSession(target, pairingCode) }
                    .setNegativeButton("取消", null)
                    .show()
        }
    }

    private fun startSession(target: ConnectTarget, pairingCode: String?) {
        val refused = SessionManager.connect(this, target, pairingCode)
        if (refused != null) {
            showError(refusalText(refused) { SessionTexts.cooldown(it, target) })
            return
        }
        // 不把配对码留在输入框里。
        binding.codeInput.text?.clear()
        openRemoteScreen()
    }

    private fun openLoopback(withToken: Boolean) {
        val refused = LoopbackHost.connect(this, withToken)
        if (refused != null) {
            showError(refusalText(refused) { SessionTexts.cooldownWithBypass(it, LOOPBACK_BYPASS_HINT) })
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
        SessionManager.Refused.Busy -> "已经有一个连接在进行，请先断开它。"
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
        name.text = target.name.ifEmpty { "未命名的电脑" }
        detail.text = "房间 ${target.room}"
        address.text = target.address

        fun reconnect() {
            val parsed = try {
                ConnectTargetParser.parse(target.address, room = target.room, deviceName = settings.deviceName, guest = target.guest)
            } catch (e: ConnectTargetException) {
                showError(e.message ?: "地址格式不对。")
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
                .setTitle("删除这条记录？")
                .setMessage(target.address)
                .setPositiveButton("删除") { _, _ ->
                    settings.removeRecentTarget(target)
                    renderRecent()
                }
                .setNegativeButton("取消", null)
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

        /** 本地回环宿主不是真实的电脑，没有二维码可扫：点一下按钮就是不受暂停影响的令牌方式。 */
        private const val LOOPBACK_BYPASS_HINT = "点一下「本地回环测试」也可以：带令牌的方式不受这次暂停影响。"
    }
}

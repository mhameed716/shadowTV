package com.shadowtv.app.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.shadowtv.app.databinding.ActivityAppsBinding
import com.shadowtv.app.databinding.DialogFullscreenCastBinding
import com.shadowtv.app.dlna.CastSessionManager
import com.shadowtv.app.model.InstalledApp
import com.shadowtv.app.service.ScreenCastService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

class AppsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppsBinding
    private lateinit var appAdapter: AppGridAdapter
    private var fullScreenPopupDialog: Dialog? = null
    private var hasAutoShownPopup = false

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenCastService::class.java).apply {
                action = ScreenCastService.ACTION_START
                putExtra(ScreenCastService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCastService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(
                this,
                "بدأ بث شاشة الهاتف كاملة إلى الشاشة!",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            CastSessionManager.pendingPackageToLaunch = null
            Toast.makeText(
                this,
                "يلزم السماح بالتقاط الشاشة لعرض الهاتف على التلفزيون",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupAppsGrid()
        setupListeners()
        observeCastState()
        loadAllInstalledApps()

        // إظهار الواجهة المنبثقة تلقائياً فور فتح الواجهة الثانية (إذا لم يكن البث نشطاً بالفعل)
        if (savedInstanceState == null && !CastSessionManager.isCasting.value) {
            hasAutoShownPopup = true
            binding.root.post {
                if (!isFinishing && !isDestroyed) {
                    showFullScreenCastPopup()
                }
            }
        }
    }

    override fun onDestroy() {
        fullScreenPopupDialog?.dismiss()
        fullScreenPopupDialog = null
        super.onDestroy()
    }

    private fun setupAppsGrid() {
        appAdapter = AppGridAdapter { selectedApp ->
            onAppSelected(selectedApp)
        }
        binding.rvApps.layoutManager = GridLayoutManager(this, 4)
        binding.rvApps.setHasFixedSize(true)
        binding.rvApps.adapter = appAdapter
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener {
            finish()
        }

        // زر في الأعلى لإظهار الواجهة المنبثقة في أي وقت
        binding.btnPopupTriggerTop.setOnClickListener {
            showFullScreenCastPopup()
        }

        // الزر الدائم المباشر لعرض شاشة الهاتف كاملة على الشاشة
        binding.btnFullScreenAction.setOnClickListener {
            if (CastSessionManager.isCasting.value) {
                showFullScreenCastPopup()
            } else {
                CastSessionManager.pendingPackageToLaunch = null
                requestFullScreenMirroring()
            }
        }

        binding.btnStopCast.setOnClickListener {
            val stopIntent = Intent(this, ScreenCastService::class.java).apply {
                action = ScreenCastService.ACTION_STOP
            }
            startService(stopIntent)
        }

        binding.tvBrowserStudioLink.setOnClickListener {
            val url = CastSessionManager.streamWebUrl.value
            if (!url.isNullOrBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("shadowTV Browser URL", url))
                Toast.makeText(
                    this,
                    "تم نسخ رابط واجهة المتصفح: $url",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.etSearchApps.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                appAdapter.filter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun observeCastState() {
        lifecycleScope.launch {
            combine(
                CastSessionManager.connectedDevice,
                CastSessionManager.isCasting,
                CastSessionManager.castStatusMessage,
                CastSessionManager.streamWebUrl
            ) { device, casting, statusMsg, webUrl ->
                 arrayOf(device, casting, statusMsg, webUrl)
            }.collect { arr ->
                val device = arr[0] as? com.shadowtv.app.model.TvDevice
                val casting = arr[1] as Boolean
                val statusMsg = arr[2] as String
                val webUrl = arr[3] as? String

                binding.tvTargetTvName.text = if (device != null) {
                    "الشاشة المتصلة: ${device.displayTitle}"
                } else {
                    "لم يتم تحديد شاشة بعد (يعمل عبر الرابط المحلي أيضاً)"
                }

                binding.tvStreamStatus.text = statusMsg
                binding.btnStopCast.visibility = if (casting) View.VISIBLE else View.GONE
                binding.btnFullScreenAction.text = if (casting) {
                    "البث المباشر للشاشة نشط الآن (إعدادات البث)"
                } else {
                    "اعرض الشاشة حق الهاتف كاملة على الشاشة"
                }

                if (casting && !webUrl.isNullOrBlank()) {
                    binding.tvBrowserStudioLink.visibility = View.VISIBLE
                    binding.tvBrowserStudioLink.text =
                        "🌐 واجهة المتصفح (تسجيل فيديو + التقاط صور): $webUrl (نسخ)"
                } else {
                    binding.tvBrowserStudioLink.visibility = View.GONE
                }
            }
        }
    }

    private fun loadAllInstalledApps() {
        binding.progressApps.visibility = View.VISIBLE
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) {
                val pm = packageManager
                val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolveInfos = pm.queryIntentActivities(mainIntent, 0)
                val collator = Collator.getInstance(Locale("ar"))

                resolveInfos
                    .asSequence()
                    .mapNotNull { ri ->
                        val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                        if (pkg == packageName) return@mapNotNull null
                        val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
                            .ifEmpty { pkg }
                        val icon = ri.loadIcon(pm)
                        InstalledApp(
                            name = label,
                            packageName = pkg,
                            icon = icon
                        )
                    }
                    .distinctBy { it.packageName }
                    .sortedWith { a, b -> collator.compare(a.name, b.name) }
                    .toList()
            }

            binding.progressApps.visibility = View.GONE
            appAdapter.setApps(apps)
            binding.tvAppCount.text = "جميع تطبيقات الهاتف (${apps.size} تطبيق)"
        }
    }

    private fun onAppSelected(app: InstalledApp) {
        if (CastSessionManager.isCasting.value) {
            // البث نشط بالفعل: افتح التطبيق فوراً ليظهر على التلفزيون
            val launchIntent = packageManager.getLaunchIntentForPackage(app.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            } else {
                Toast.makeText(this, "تعذر فتح ${app.name}", Toast.LENGTH_SHORT).show()
            }
        } else {
            // ابدأ البث الكامل للشاشة ثم افتح التطبيق المختار تلقائياً
            CastSessionManager.pendingPackageToLaunch = app.packageName
            requestFullScreenMirroring()
        }
    }

    /**
     * الواجهة المنبثقة في الواجهة الثانية:
     * "اعرض الشاشة حق الهاتف كاملة على الشاشة"
     */
    private fun showFullScreenCastPopup() {
        if (fullScreenPopupDialog?.isShowing == true) return

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val popupBinding = DialogFullscreenCastBinding.inflate(layoutInflater)
        dialog.setContentView(popupBinding.root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.90).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val connected = CastSessionManager.connectedDevice.value
        popupBinding.tvPopupDeviceInfo.text = if (connected != null) {
            "الشاشة المتصلة: ${connected.displayTitle}"
        } else {
            "بث مباشر عبر شبكة Wi-Fi المحلية"
        }

        popupBinding.btnStartFullScreenCast.setOnClickListener {
            dialog.dismiss()
            CastSessionManager.pendingPackageToLaunch = null
            requestFullScreenMirroring()
        }

        popupBinding.btnDismissPopup.setOnClickListener {
            dialog.dismiss()
        }

        fullScreenPopupDialog = dialog
        dialog.show()
    }

    private fun requestFullScreenMirroring() {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpManager.createScreenCaptureIntent())
    }
}

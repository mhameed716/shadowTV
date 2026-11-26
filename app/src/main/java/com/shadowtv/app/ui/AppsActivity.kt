package com.shadowtv.app.ui

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.shadowtv.app.R
import com.shadowtv.app.databinding.ActivityAppsBinding
import com.shadowtv.app.databinding.DialogFullscreenCastBinding
import com.shadowtv.app.dlna.AudioSourceMode
import com.shadowtv.app.dlna.CastSessionManager
import com.shadowtv.app.dlna.DlnaController
import com.shadowtv.app.model.InstalledApp
import com.shadowtv.app.model.TvDevice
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

    private val audioPermBeforeCastLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        launchScreenProjectionConsent()
    }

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
                "بدأ بث شاشة وصوت الهاتف إلى الشاشة!",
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
        setupAudioStudioControls()
        observeCastState()
        observeAudioState()
        loadAllInstalledApps()

        // إظهار الواجهة المنبثقة تلقائياً فور فتح الواجهة الثانية
        if (savedInstanceState == null && !CastSessionManager.isCasting.value) {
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

        binding.btnPopupTriggerTop.setOnClickListener {
            showFullScreenCastPopup()
        }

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
                    "تم نسخ رابط استوديو المتصفح: $url",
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

    private fun setupAudioStudioControls() {
        binding.btnAudioInternal.setOnClickListener {
            CastSessionManager.setAudioSourceMode(AudioSourceMode.INTERNAL)
            Toast.makeText(this, "🔊 تم التبديل إلى صوت الهاتف الداخلي", Toast.LENGTH_SHORT).show()
        }

        binding.btnAudioMic.setOnClickListener {
            CastSessionManager.setAudioSourceMode(AudioSourceMode.MIC)
            Toast.makeText(this, "🎙️ تم التبديل إلى صوت الميكروفون", Toast.LENGTH_SHORT).show()
        }

        binding.btnAudioMute.setOnClickListener {
            CastSessionManager.setAudioSourceMode(AudioSourceMode.MUTE)
            Toast.makeText(this, "🔇 تم كتم صوت البث", Toast.LENGTH_SHORT).show()
        }

        binding.btnAudioGain.setOnClickListener {
            val nextGain = when (CastSessionManager.audioGainPercent.value) {
                100 -> 150
                150 -> 200
                else -> 100
            }
            CastSessionManager.setAudioGainPercent(nextGain)
            Toast.makeText(this, "⚡ تضخيم الصوت: $nextGain%", Toast.LENGTH_SHORT).show()
        }

        binding.btnTvVolDown.setOnClickListener {
            adjustTvVolume(-10)
        }

        binding.btnTvVolUp.setOnClickListener {
            adjustTvVolume(+10)
        }
    }

    private fun adjustTvVolume(delta: Int) {
        val newVol = (CastSessionManager.tvVolume.value + delta).coerceIn(0, 100)
        CastSessionManager.updateTvVolumeState(newVol)
        val device = CastSessionManager.connectedDevice.value
        if (device != null) {
            lifecycleScope.launch {
                val ok = DlnaController.setTvVolume(device, newVol)
                if (!ok && device.renderingControlUrl == null) {
                    Toast.makeText(
                        this@AppsActivity,
                        "تم ضبط المستوى $newVol% (تأكد من دعم الشاشة للتحكم بالصوت عبر DLNA)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun observeAudioState() {
        lifecycleScope.launch {
            combine(
                CastSessionManager.audioSourceMode,
                CastSessionManager.audioGainPercent,
                CastSessionManager.tvVolume
            ) { mode, gain, tvVol ->
                Triple(mode, gain, tvVol)
            }.collect { (mode, gain, tvVol) ->
                styleAudioSegButton(binding.btnAudioInternal, mode == AudioSourceMode.INTERNAL)
                styleAudioSegButton(binding.btnAudioMic, mode == AudioSourceMode.MIC)
                styleAudioSegButton(binding.btnAudioMute, mode == AudioSourceMode.MUTE)

                binding.btnAudioGain.text = "⚡ تضخيم: $gain%"
                binding.tvVolumeLabel.text = "صوت شاشة التلفزيون: $tvVol%"
            }
        }
    }

    private fun styleAudioSegButton(btn: TextView, selected: Boolean) {
        if (selected) {
            btn.setBackgroundResource(R.drawable.bg_seg_selected)
            btn.setTextColor(ContextCompat.getColor(this, R.color.white))
        } else {
            btn.setBackgroundResource(R.drawable.bg_seg_unselected)
            btn.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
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
                val device = arr[0] as? TvDevice
                val casting = arr[1] as Boolean
                val statusMsg = arr[2] as String
                val webUrl = arr[3] as? String

                binding.tvTargetTvName.text = if (device != null) {
                    "📺 الشاشة المتصلة: ${device.displayTitle}"
                } else {
                    "📡 بث مباشر عبر شبكة Wi-Fi المحلية"
                }

                binding.tvStreamStatus.text = statusMsg
                binding.btnStopCast.visibility = if (casting) View.VISIBLE else View.GONE
                binding.btnFullScreenAction.text = if (casting) {
                    "🟢 البث نشط الآن بالصوت والصورة (خيارات البث)"
                } else {
                    "اعرض الشاشة حق الهاتف كاملة على الشاشة"
                }

                if (casting && !webUrl.isNullOrBlank()) {
                    binding.tvBrowserStudioLink.visibility = View.VISIBLE
                    binding.tvBrowserStudioLink.text =
                        "🌐 استوديو المتصفح (فيديو + صور + صوت): $webUrl (نسخ)"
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
            binding.tvAppCount.text = "جميع تطبيقات الهاتف (${apps.size} تطبيق جاهز للبث)"
        }
    }

    private fun onAppSelected(app: InstalledApp) {
        if (CastSessionManager.isCasting.value) {
            val launchIntent = packageManager.getLaunchIntentForPackage(app.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            } else {
                Toast.makeText(this, "تعذر فتح ${app.name}", Toast.LENGTH_SHORT).show()
            }
        } else {
            CastSessionManager.pendingPackageToLaunch = app.packageName
            requestFullScreenMirroring()
        }
    }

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
            "📺 الشاشة المتصلة: ${connected.displayTitle}"
        } else {
            "📡 بث مباشر عبر شبكة Wi-Fi المحلية"
        }

        popupBinding.btnStartFullScreenCast.setOnClickListener {
            dialog.dismiss()
            CastSessionManager.pendingPackageToLaunch = null
            requestFullScreenMirroring()
        }

        popupBinding.btnDismissPopup.setOnClickListener {
            dialog.dismiss()
        }

        // حركة ظهور أنيقة ونابضة بالحياة للواجهة المنبثقة
        popupBinding.root.scaleX = 0.88f
        popupBinding.root.scaleY = 0.88f
        popupBinding.root.alpha = 0f
        popupBinding.root.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(240)
            .setInterpolator(OvershootInterpolator(1.1f))
            .start()

        fullScreenPopupDialog = dialog
        dialog.show()
    }

    private fun requestFullScreenMirroring() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermBeforeCastLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchScreenProjectionConsent()
        }
    }

    private fun launchScreenProjectionConsent() {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpManager.createScreenCaptureIntent())
    }
}

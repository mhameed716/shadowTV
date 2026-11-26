package com.shadowtv.app.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.LinearInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.shadowtv.app.databinding.ActivityConnectionBinding
import com.shadowtv.app.databinding.DialogManualIpBinding
import com.shadowtv.app.dlna.CastSessionManager
import com.shadowtv.app.dlna.DlnaDiscoveryManager
import com.shadowtv.app.dlna.NetworkUtils
import com.shadowtv.app.model.TvDevice
import com.shadowtv.app.service.ScreenCastService
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class ConnectionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConnectionBinding
    private lateinit var discoveryManager: DlnaDiscoveryManager
    private lateinit var deviceAdapter: DeviceAdapter
    private var scanJob: Job? = null
    private var pulseAnimator: ObjectAnimator? = null
    private var refreshSpinAnimator: ObjectAnimator? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshWifiBanner()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityConnectionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        discoveryManager = DlnaDiscoveryManager(this)
        setupDeviceRecycler()
        setupClickListeners()
        startHeroPulseAnimation()
        observeSessionState()
        restoreLastSavedDevice()
        requestHelpfulRuntimePermissions()
        startDeviceScan()
    }

    override fun onResume() {
        super.onResume()
        refreshWifiBanner()
    }

    override fun onDestroy() {
        pulseAnimator?.cancel()
        refreshSpinAnimator?.cancel()
        super.onDestroy()
    }

    private fun startHeroPulseAnimation() {
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            binding.viewPulseRing,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.24f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.24f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.85f, 0.15f)
        ).apply {
            duration = 1500
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun setupDeviceRecycler() {
        deviceAdapter = DeviceAdapter { device, isCurrentlyConnected ->
            if (isCurrentlyConnected) {
                disconnectFromDevice()
            } else {
                connectToDevice(device, navigateToApps = true)
            }
        }
        binding.rvDevices.layoutManager = LinearLayoutManager(this)
        binding.rvDevices.adapter = deviceAdapter
    }

    private fun setupClickListeners() {
        binding.btnRefresh.setOnClickListener {
            startDeviceScan()
        }

        binding.btnGoToApps.setOnClickListener {
            startActivity(Intent(this, AppsActivity::class.java))
        }

        binding.btnAddManualIp.setOnClickListener {
            showManualIpDialog()
        }

        binding.btnSystemMiracast.setOnClickListener {
            openSystemCastSettings()
        }

        binding.btnHelp.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("دليل shadowTV السريع")
                .setMessage(
                    "1. تأكد من اتصال الهاتف والشاشة بنفس شبكة Wi-Fi.\n\n" +
                        "2. اختر شاشتك من القائمة (مثل TUBIO [192.168.0.232]) واضغط على «اتصال».\n\n" +
                        "3. ستنتقل تلقائياً إلى استوديو البث وجميع التطبيقات لبدء عرض شاشة الهاتف كاملة مع الصوت الداخلي النقي وتسجيل الفيديو والتقاط الصور!"
                )
                .setPositiveButton("ممتاز", null)
                .show()
        }
    }

    private fun observeSessionState() {
        lifecycleScope.launch {
            combine(
                CastSessionManager.discoveredDevices,
                CastSessionManager.connectedDevice
            ) { devices, connected ->
                Pair(devices, connected)
            }.collect { (devices, connected) ->
                deviceAdapter.submitList(devices, connected?.ipAddress)

                if (devices.isEmpty()) {
                    binding.rvDevices.visibility = View.GONE
                    binding.layoutEmptyDevices.visibility = View.VISIBLE
                } else {
                    binding.rvDevices.visibility = View.VISIBLE
                    binding.layoutEmptyDevices.visibility = View.GONE
                }

                if (connected != null) {
                    binding.tvConnectedDevice.visibility = View.VISIBLE
                    binding.tvConnectedDevice.text = "🟢 متصل بـ: ${connected.displayTitle}"
                } else {
                    binding.tvConnectedDevice.visibility = View.GONE
                }
            }
        }
    }

    private fun startDeviceScan() {
        refreshWifiBanner()
        scanJob?.cancel()
        refreshSpinAnimator?.cancel()
        refreshSpinAnimator = ObjectAnimator.ofFloat(binding.btnRefresh, View.ROTATION, 0f, 360f).apply {
            duration = 900
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }

        scanJob = lifecycleScope.launch {
            binding.progressScan.visibility = View.VISIBLE
            binding.tvEmptyTitle.text = "جاري البحث عن الشاشات المتاحة على Wi-Fi…"
            CastSessionManager.clearDiscoveredKeepConnected()

            val prefs = getSharedPreferences("shadowtv_prefs", Context.MODE_PRIVATE)
            val savedIp = prefs.getString("last_tv_ip", null)
            val savedName = prefs.getString("last_tv_name", "TUBIO") ?: "TUBIO"
            if (!savedIp.isNullOrBlank()) {
                launch {
                    discoveryManager.probeDeviceByIp(savedIp, savedName)
                }
            }

            val found = discoveryManager.discoverDevices(timeoutMs = 3800)
            binding.progressScan.visibility = View.GONE
            refreshSpinAnimator?.cancel()
            binding.btnRefresh.rotation = 0f

            if (found.isEmpty() && CastSessionManager.discoveredDevices.value.isEmpty()) {
                binding.tvEmptyTitle.text = "لم يتم العثور على شاشات تلقائياً بعد"
            }
        }
    }

    private fun connectToDevice(device: TvDevice, navigateToApps: Boolean) {
        CastSessionManager.setConnectedDevice(device)
        getSharedPreferences("shadowtv_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("last_tv_ip", device.ipAddress)
            .putString("last_tv_name", device.name)
            .apply()

        Toast.makeText(this, "تم الاتصال بـ ${device.displayTitle}", Toast.LENGTH_SHORT).show()
        if (navigateToApps) {
            startActivity(Intent(this, AppsActivity::class.java))
        }
    }

    private fun disconnectFromDevice() {
        val stopIntent = Intent(this, ScreenCastService::class.java).apply {
            action = ScreenCastService.ACTION_STOP
        }
        startService(stopIntent)
        CastSessionManager.setConnectedDevice(null)
        Toast.makeText(this, "تم قطع الاتصال بالشاشة", Toast.LENGTH_SHORT).show()
    }

    private fun showManualIpDialog() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dlgBinding = DialogManualIpBinding.inflate(layoutInflater)
        dialog.setContentView(dlgBinding.root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.90).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val prefs = getSharedPreferences("shadowtv_prefs", Context.MODE_PRIVATE)
        dlgBinding.etManualIp.setText(prefs.getString("last_tv_ip", "192.168.0.232"))
        dlgBinding.etManualName.setText(prefs.getString("last_tv_name", "TUBIO"))

        dlgBinding.btnCancelManual.setOnClickListener {
            dialog.dismiss()
        }

        dlgBinding.btnConfirmManual.setOnClickListener {
            val ip = dlgBinding.etManualIp.text?.toString()?.trim().orEmpty()
            val name = dlgBinding.etManualName.text?.toString()?.trim().ifNullOrBlank("TUBIO")
            if (ip.isEmpty()) {
                Toast.makeText(this, "يرجى إدخال عنوان IP", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dlgBinding.btnConfirmManual.isEnabled = false
            dlgBinding.btnConfirmManual.text = "جاري الفحص…"
            lifecycleScope.launch {
                val device = discoveryManager.probeDeviceByIp(ip, name)
                dialog.dismiss()
                connectToDevice(device, navigateToApps = true)
            }
        }

        dialog.show()
    }

    private fun openSystemCastSettings() {
        try {
            startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "تعذر فتح إعدادات البث اللاسلكي", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun restoreLastSavedDevice() {
        val prefs = getSharedPreferences("shadowtv_prefs", Context.MODE_PRIVATE)
        val savedIp = prefs.getString("last_tv_ip", null)
        val savedName = prefs.getString("last_tv_name", null)
        if (!savedIp.isNullOrBlank() && !savedName.isNullOrBlank()) {
            lifecycleScope.launch {
                discoveryManager.probeDeviceByIp(savedIp, savedName)
            }
        }
    }

    private fun requestHelpfulRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun refreshWifiBanner() {
        binding.tvWifiStatus.text = "📶 ${NetworkUtils.getWifiStatusDisplay(this)}"
    }

    private fun String?.ifNullOrBlank(defaultVal: String): String {
        return if (this.isNullOrBlank()) defaultVal else this
    }
}

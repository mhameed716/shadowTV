package com.shadowtv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.shadowtv.app.R
import com.shadowtv.app.databinding.ItemDeviceBinding
import com.shadowtv.app.model.TvDevice

class DeviceAdapter(
    private val onConnectToggle: (TvDevice, Boolean) -> Unit
) : RecyclerView.Adapter<DeviceAdapter.DeviceViewHolder>() {

    private val items = mutableListOf<TvDevice>()
    private var connectedIp: String? = null

    fun submitList(devices: List<TvDevice>, currentConnectedIp: String?) {
        items.clear()
        items.addAll(devices)
        connectedIp = currentConnectedIp
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceViewHolder {
        val binding = ItemDeviceBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return DeviceViewHolder(binding)
    }

    override fun onBindViewHolder(holder: DeviceViewHolder, position: Int) {
        val device = items[position]
        val isConnected = device.ipAddress == connectedIp
        holder.bind(device, isConnected)
    }

    override fun getItemCount(): Int = items.size

    inner class DeviceViewHolder(
        private val binding: ItemDeviceBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(device: TvDevice, isConnected: Boolean) {
            val ctx = binding.root.context
            binding.tvDeviceName.text = device.name
            binding.tvDeviceIp.text = "[${device.ipAddress}]"
            binding.tvDeviceConnectedBadge.visibility = if (isConnected) View.VISIBLE else View.GONE

            if (isConnected) {
                binding.btnConnectToggle.text = "قطع الاتصال"
                binding.btnConnectToggle.setBackgroundResource(R.drawable.bg_pill_outline)
                binding.btnConnectToggle.setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_primary)
                )
            } else {
                binding.btnConnectToggle.text = "اتصال"
                binding.btnConnectToggle.setBackgroundResource(R.drawable.bg_cta_gradient)
                binding.btnConnectToggle.setTextColor(
                    ContextCompat.getColor(ctx, R.color.white)
                )
            }

            binding.btnConnectToggle.setOnClickListener {
                onConnectToggle(device, isConnected)
            }
            binding.root.setOnClickListener {
                onConnectToggle(device, isConnected)
            }
        }
    }
}

package com.shadowtv.app.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.shadowtv.app.databinding.ItemAppBinding
import com.shadowtv.app.model.InstalledApp

class AppGridAdapter(
    private val onAppClicked: (InstalledApp) -> Unit
) : RecyclerView.Adapter<AppGridAdapter.AppViewHolder>() {

    private val allApps = mutableListOf<InstalledApp>()
    private val visibleApps = mutableListOf<InstalledApp>()
    private var currentQuery: String = ""

    fun setApps(apps: List<InstalledApp>) {
        allApps.clear()
        allApps.addAll(apps)
        filter(currentQuery)
    }

    fun filter(query: String) {
        currentQuery = query.trim()
        visibleApps.clear()
        if (currentQuery.isEmpty()) {
            visibleApps.addAll(allApps)
        } else {
            val q = currentQuery.lowercase()
            visibleApps.addAll(
                allApps.filter {
                    it.name.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                }
            )
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemAppBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return AppViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(visibleApps[position])
    }

    override fun getItemCount(): Int = visibleApps.size

    inner class AppViewHolder(
        private val binding: ItemAppBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(app: InstalledApp) {
            binding.ivAppIcon.setImageDrawable(app.icon)
            binding.tvAppName.text = app.name
            binding.root.setOnClickListener { view ->
                view.animate()
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(90)
                    .withEndAction {
                        view.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(110)
                            .withEndAction { onAppClicked(app) }
                            .start()
                    }
                    .start()
            }
        }
    }
}

/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Every value, its current reading, and whether it is published.
 *
 * The readings refresh whether or not the collector is running: the point of a
 * preview is to see what WOULD go out before committing to it.
 */
class ValuesTab(private val activity: MainActivity, root: View) {

    private val list: LinearLayout = root.findViewById(R.id.metricList)
    private val selectionCount: TextView = root.findViewById(R.id.selectionCount)

    private val boxes = LinkedHashMap<String, CheckBox>()
    private val valueViews = LinkedHashMap<String, TextView>()
    private var suppress = false

    init {
        val inflater = LayoutInflater.from(activity)
        Metrics.ALL.forEach { m ->
            val row = inflater.inflate(R.layout.row_metric, list, false)
            row.findViewById<TextView>(R.id.name).text = m.name
            row.findViewById<TextView>(R.id.key).text = buildString {
                append(m.key)
                m.unit?.let { append("  ·  ").append(it) }
                if (m.needsLocation) append("  ·  ").append(activity.getString(R.string.location_tag))
            }
            val box = row.findViewById<CheckBox>(R.id.enabled)
            box.setOnCheckedChangeListener { _, checked ->
                if (suppress) return@setOnCheckedChangeListener
                if (checked && m.needsLocation && !activity.collector.hasLocationPermission()) {
                    activity.requestLocationPermission()
                }
                persist()
            }
            // Tapping anywhere on the row toggles it - a checkbox alone is a
            // small target in a list this long.
            row.setOnClickListener { box.isChecked = !box.isChecked }
            boxes[m.key] = box
            valueViews[m.key] = row.findViewById(R.id.value)
            list.addView(row)
        }

        root.findViewById<Button>(R.id.allOn).setOnClickListener { setAll(true) }
        root.findViewById<Button>(R.id.allOff).setOnClickListener { setAll(false) }
    }

    fun refresh() {
        val cfg = Settings.load(activity)
        suppress = true
        boxes.forEach { (key, box) ->
            val want = cfg.isSelected(key)
            if (box.isChecked != want) box.isChecked = want
        }
        suppress = false
        selectionCount.text = activity.resources.getQuantityString(
            R.plurals.selection_count,
            Metrics.selected(cfg).size,
            Metrics.selected(cfg).size,
            Metrics.ALL.size,
        )
        refreshValues()
    }

    fun refreshValues() {
        val values = activity.collector.collect(
            withLocation = activity.collector.hasLocationPermission(),
        )
        valueViews.forEach { (key, view) ->
            val metric = Metrics.ALL.first { it.key == key }
            val raw = values[key]
            view.text = when {
                raw == null -> "–"
                metric.unit != null -> "$raw ${metric.unit}"
                else -> raw
            }
            view.alpha = if (boxes[key]?.isChecked == true) 1f else 0.35f
        }
    }

    /** Called when a location request was refused. */
    fun clearLocationMetrics() {
        suppress = true
        Metrics.ALL.filter { it.needsLocation }.forEach { boxes[it.key]?.isChecked = false }
        suppress = false
        persist()
    }

    private fun setAll(on: Boolean) {
        suppress = true
        boxes.forEach { (key, box) ->
            val metric = Metrics.ALL.first { it.key == key }
            // "All on" must not silently ask for location; those stay off
            // unless the permission is already there.
            box.isChecked = on &&
                (!metric.needsLocation || activity.collector.hasLocationPermission())
        }
        suppress = false
        persist()
    }

    private fun persist() {
        val selected = boxes.filterValues { it.isChecked }.keys.toSet()
        val cfg = Settings.load(activity)
        // Always store the explicit set, never collapse "all of them" to null.
        // Null is the never-configured default and means "everything except the
        // location-gated values", so writing it back for a full selection threw
        // the two WiFi values away - ticking the fourteenth box silently undid
        // the two the user had just asked for.
        Settings.save(activity, cfg.copy(selectedKeys = selected))
        refresh()
        activity.nudgeCollector()
    }
}

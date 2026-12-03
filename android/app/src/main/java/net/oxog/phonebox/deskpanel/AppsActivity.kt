package net.oxog.phonebox.deskpanel

import android.app.Activity
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Fork: a plain app drawer. With the panel as the phone's home app the system launcher will not open on request
 * (MIUI refuses), so the overview's "Apps" button lands here: every launchable app, a search field, one tap to open.
 */
class AppsActivity : Activity() {
    private val theme by lazy { BridgeTheme(this) }
    private var all: List<ResolveInfo> = emptyList()
    private var shown: List<ResolveInfo> = emptyList()
    private lateinit var grid: GridView
    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val cell = (convertView as? LinearLayout) ?: LinearLayout(this@AppsActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(theme.dp(4), theme.dp(10), theme.dp(4), theme.dp(10))
                addView(ImageView(context), LinearLayout.LayoutParams(theme.dp(52), theme.dp(52)))
                addView(TextView(context).apply {
                    setTextColor(theme.text); textSize = 12f; gravity = Gravity.CENTER; maxLines = 2
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = theme.dp(6) })
            }
            val app = shown[position]
            (cell.getChildAt(0) as ImageView).setImageDrawable(app.loadIcon(packageManager))
            (cell.getChildAt(1) as TextView).text = app.loadLabel(packageManager)
            return cell
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!theme.dark) setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.page)
            setPadding(theme.dp(12), theme.dp(16), theme.dp(12), 0)
        }
        column.addView(TextView(this).apply {
            text = "Apps"; textSize = 26f; typeface = Typeface.DEFAULT_BOLD; setTextColor(theme.text)
        })
        val search = EditText(this).apply {
            hint = "Suchen"; setSingleLine(); setTextColor(theme.text); setHintTextColor(theme.muted)
        }
        column.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = theme.dp(88)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            adapter = this@AppsActivity.adapter
            setOnItemClickListener { _, _, position, _ ->
                val a = shown[position].activityInfo
                try {
                    startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(a.packageName, a.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    finish()
                } catch (_: Exception) {}
            }
        }
        column.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        theme.keepClearOfSystemBars(column)
        setContentView(column)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { filter(s?.toString().orEmpty()) }
        })
        // loading every label takes a moment on a phone with many apps: off the main thread
        Executors.newSingleThreadExecutor().execute {
            val apps = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .filter { it.activityInfo.packageName != packageName }
                .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
            runOnUiThread { all = apps; filter(search.text.toString()) }
        }
    }

    private fun filter(q: String) {
        val t = q.trim().lowercase()
        shown = if (t.isEmpty()) all else all.filter { it.loadLabel(packageManager).toString().lowercase().contains(t) }
        adapter.notifyDataSetChanged()
    }
}

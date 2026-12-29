package net.ryuya_dev.fjhometweaks.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import java.io.IOException
import net.ryuya_dev.fjhometweaks.R

/** 一覧と本文を別々に開き、戻ったときに一覧のスクロール位置を保つ。 */
class LicensesActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_licenses)
        findViewById<View>(R.id.root_container).applyEdgeToEdgeInsets()
        setSupportActionBar(findViewById<MaterialToolbar>(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val component = intent.getStringExtra(EXTRA_COMPONENT)
        val entry = LicenseCatalog.entries.find { it.component == component }
        if (entry == null) showList() else showText(entry)
    }

    private fun showList() {
        val container = findViewById<LinearLayout>(R.id.license_content)
        for (entry in LicenseCatalog.entries) {
            val row = layoutInflater.inflate(R.layout.item_license, container, false)
            val name = getString(entry.nameResId)
            row.findViewById<TextView>(R.id.license_name).text =
                if (entry.version.isEmpty()) name
                else getString(R.string.license_name_version, name, entry.version)
            row.findViewById<TextView>(R.id.license_summary).text = entry.license
            row.setOnClickListener {
                startActivity(Intent(this, LicensesActivity::class.java).putExtra(EXTRA_COMPONENT, entry.component))
            }
            container.addView(row)
        }
    }

    private fun showText(entry: LicenseCatalog.Entry) {
        setTitle(entry.nameResId)
        findViewById<TextView>(R.id.license_component).apply {
            text = getString(R.string.license_component_details, entry.component, entry.license)
            visibility = View.VISIBLE
        }
        findViewById<TextView>(R.id.license_text).apply {
            text = try {
                assets.open(entry.assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: IOException) {
                getString(R.string.license_read_error)
            }
            visibility = View.VISIBLE
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private companion object {
        const val EXTRA_COMPONENT = "component"
    }
}

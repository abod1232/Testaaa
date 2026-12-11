package com.oscartv

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.FragmentContainerView
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

class OscarTvSettings : BottomSheetDialogFragment() {

    class PrefsFragment : PreferenceFragmentCompat() {
        private val TAG = "OscarTvSettings"

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            val context = requireContext()
            val screen = preferenceManager.createPreferenceScreen(context)
            preferenceScreen = screen

            fun createSwitch(title: String, key: String, default: Boolean): SwitchPreferenceCompat {
                val pref = SwitchPreferenceCompat(context)
                pref.key = key
                pref.title = title
                pref.setDefaultValue(default)
                pref.setOnPreferenceChangeListener { _, newValue ->
                    Log.d(TAG, "Setting CHANGED: $key -> $newValue")
                    true
                }
                return pref
            }

            // ================= عام والصفحة الرئيسية =================
            val generalCat = PreferenceCategory(context).apply { title = "عام" }
            screen.addPreference(generalCat)

            generalCat.addPreference(createSwitch("البانر العلوي (المميز)", "oscar_banner", true))
            generalCat.addPreference(createSwitch("فئات الصفحة الرئيسية (تحديث وتخزين بالذاكرة)", "oscar_dynamic_home", true))

            val clearCachePref = androidx.preference.Preference(context).apply {
                title = "تحديث الفئات المحفوظة (مسح الكاش)"
                summary = "اضغط هنا لإجبار التطبيق على جلب الفئات المتغيرة من السيرفر فوراً"
                setOnPreferenceClickListener {
                    try {
                        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
                        prefs.edit().remove("oscar_cached_groups_v1").apply()
                        Toast.makeText(context, "تم مسح الكاش بنجاح، اسحب الشاشة للتحديث", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error clearing cache: ${e.message}")
                    }
                    true
                }
            }
            generalCat.addPreference(clearCachePref)

            // ================= الفئات الثابتة الأساسية =================
            val fixedCat = PreferenceCategory(context).apply { title = "الفئات الثابتة الأساسية" }
            screen.addPreference(fixedCat)

            fixedCat.addPreference(createSwitch("الأفلام", "oscar_tab_movies", true))
            fixedCat.addPreference(createSwitch("المسلسلات", "oscar_tab_series", true))
            fixedCat.addPreference(createSwitch("الأنمي", "oscar_tab_anime", true))
            fixedCat.addPreference(createSwitch("المصارعة", "oscar_tab_wrestling", true))
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val fragmentContainer = FragmentContainerView(requireContext())
        fragmentContainer.id = View.generateViewId()
        return fragmentContainer
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        childFragmentManager.beginTransaction().replace(view.id, PrefsFragment()).commit()
    }
}

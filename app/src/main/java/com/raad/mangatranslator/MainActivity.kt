package com.raad.mangatranslator

import android.content.ComponentName
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import com.raad.mangatranslator.service.ReadingSession
import com.raad.mangatranslator.service.ScrollMode
import com.raad.mangatranslator.service.ScrollAccessibilityService
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.raad.mangatranslator.databinding.ActivityMainBinding
import com.raad.mangatranslator.service.ScreenCaptureService
import com.raad.mangatranslator.util.PortalSite
import com.raad.mangatranslator.util.QuickPortalManager
import com.raad.mangatranslator.util.ReadingSiteStore
import com.raad.mangatranslator.util.SecurePreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    // Activity and service lifecycle callbacks run on the main thread. Keep
    // a count for multi-window / overlapping instances without retaining a View.
    companion object {
        private var started = 0
        internal val isOnScreen get() = started > 0
    }

    private var launchNotice: Toast? = null

    private fun showLaunchNotice(message: String, duration: Int) {
        launchNotice?.cancel()
        launchNotice = Toast.makeText(this, message, duration).also { it.show() }
    }

    override fun onStart() {
        super.onStart()
        ReadingSession.observe(refreshSession)
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, grantObserver
        )
        if (++started == 1) ScreenCaptureService.instance?.invalidateContent(clearOverlay = true)
    }

    override fun onPause() {
        // A system Toast can outlive this Activity and become text on page one.
        launchNotice?.cancel()
        launchNotice = null
        super.onPause()
    }

    override fun onStop() {
        launchNotice?.cancel()
        launchNotice = null
        ReadingSession.remove(refreshSession)
        contentResolver.unregisterContentObserver(grantObserver)
        if (--started == 0 && !isChangingConfigurations) {
            ScreenCaptureService.instance?.onReaderUncovered()
        }
        super.onStop()
    }

    private lateinit var binding: ActivityMainBinding

    private val languages = listOf("Auto-Detect", "English", "Japanese", "Korean", "Chinese")
    private val langCodes = listOf("auto", "en", "ja", "ko", "zh")

    private val prefs by lazy { getSharedPreferences("raad_translator_prefs", Context.MODE_PRIVATE) }
    private val readingSites by lazy { ReadingSiteStore(prefs) }
    private var selectedReadingCategory: String? = null

    // Tracks whether the user is currently viewing the Public Portal tab or the Encrypted Private (+18) Vault tab
    private var isViewingPrivateVault = false

    // Holds a site waiting to be opened immediately after MediaProjection permission is granted
    private var pendingPortalSiteToLaunch: PortalSite? = null

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startScreenCaptureService(result.resultCode, result.data!!)
            pendingPortalSiteToLaunch?.let { site ->
                pendingPortalSiteToLaunch = null
                binding.root.postDelayed({
                    openSiteInPreferredBrowser(site)
                }, 350)
            }
        } else {
            pendingPortalSiteToLaunch = null
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        binding.tvVersion.text = "${getString(R.string.app_name)} v$version"

        setupReadingModeSelector()
        setupAutoDetectSwitch()
        setupLanguageSpinner()
        setupFontSizeSlider()
        setupTopZoneSlider()
        setupGeminiInput()
        setupButtons()
        setupNavigation()
    }

    private fun setupNavigation() {
        binding.navHome.setOnClickListener {
            binding.pageHome.visibility = View.VISIBLE
            binding.pageSettings.visibility = View.GONE
            binding.pageReading.visibility = View.GONE
        }
        binding.navSettings.setOnClickListener {
            refreshSession()
            binding.pageHome.visibility = View.GONE
            binding.pageSettings.visibility = View.VISIBLE
            binding.pageReading.visibility = View.GONE
        }
        binding.navReading.setOnClickListener {
            binding.pageHome.visibility = View.GONE
            binding.pageSettings.visibility = View.GONE
            binding.pageReading.visibility = View.VISIBLE
        }
        binding.btnReadingArabic.setOnClickListener { showReadingCategory("ar") }
        binding.btnReadingEnglish.setOnClickListener { showReadingCategory("en") }
        binding.btnReadingBack.setOnClickListener {
            selectedReadingCategory = null
            binding.readingCategories.visibility = View.VISIBLE
            binding.readingList.visibility = View.GONE
        }
        binding.btnReadingAdd.setOnClickListener { showAddReadingSite() }
    }

    private fun showReadingCategory(category: String) {
        selectedReadingCategory = category
        binding.readingCategories.visibility = View.GONE
        binding.readingList.visibility = View.VISIBLE
        binding.tvReadingListTitle.text = if (category == "ar") "مواقعي العربية" else "مواقعي الإنجليزية"
        refreshReadingSites()
    }

    private fun refreshReadingSites() {
        val category = selectedReadingCategory ?: return
        val sites = try { readingSites.list(category) } catch (_: Exception) {
            Toast.makeText(this, "تعذّر قراءة المواقع المحفوظة", Toast.LENGTH_LONG).show()
            return
        }
        val container = binding.readingSitesContainer
        container.removeAllViews()
        binding.tvReadingEmpty.visibility = if (sites.isEmpty()) View.VISIBLE else View.GONE
        for (site in sites) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val open = TextView(this).apply {
                text = "${site.title}\n${site.url}"
                textSize = 15f
                setTextColor(getColor(R.color.text_primary))
                setPadding(12, 24, 12, 24)
                contentDescription = "فتح ${site.title}"
                setOnClickListener {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(site.url))) }
                    catch (_: Exception) { Toast.makeText(this@MainActivity, "تعذّر فتح الموقع", Toast.LENGTH_SHORT).show() }
                }
            }
            val remove = Button(this).apply {
                text = "حذف"
                contentDescription = "حذف ${site.title}"
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage("حذف ${site.title} من القائمة؟")
                        .setNegativeButton("إلغاء", null)
                        .setPositiveButton("حذف") { _, _ ->
                            try { readingSites.remove(category, site.id); refreshReadingSites() }
                            catch (_: Exception) { Toast.makeText(this@MainActivity, "تعذّر حذف الموقع", Toast.LENGTH_LONG).show() }
                        }.show()
                }
            }
            row.addView(open, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(remove)
            container.addView(row)
        }
    }

    private fun showAddReadingSite() {
        val category = selectedReadingCategory ?: return
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
        }
        val title = EditText(this).apply { hint = "اسم الموقع (اختياري)"; inputType = InputType.TYPE_CLASS_TEXT }
        val url = EditText(this).apply { hint = "رابط الموقع"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        wrapper.addView(title)
        wrapper.addView(url)
        val dialog = AlertDialog.Builder(this).setTitle("إضافة موقع")
            .setView(wrapper).setNegativeButton("إلغاء", null).setPositiveButton("حفظ", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    readingSites.add(category, title.text.toString(), url.text.toString())
                    dialog.dismiss()
                    refreshReadingSites()
                } catch (e: IllegalArgumentException) {
                    url.error = e.message ?: "تأكد من الرابط"
                } catch (_: Exception) {
                    Toast.makeText(this, "تعذّر حفظ الموقع", Toast.LENGTH_LONG).show()
                }
            }
        }
        dialog.show()
    }

    private fun resolveSelectedLanguageCode(): String {
        val isAutoDetect = binding.switchAutoDetectLang.isChecked
        val langIndex = binding.spinnerSourceLang.selectedItemPosition
        return if (isAutoDetect) "auto" else (if (langIndex in langCodes.indices) langCodes[langIndex] else "auto")
    }

    private fun setupReadingModeSelector() {
        val savedMode = prefs.getString("pref_reading_mode", "novel") ?: "novel"
        if (savedMode == "manga") {
            binding.rbModeManga.isChecked = true
        } else {
            binding.rbModeNovel.isChecked = true
        }

        binding.rgReadingMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.rbModeManga) "manga" else "novel"
            prefs.edit().putString("pref_reading_mode", mode).apply()
            ScreenCaptureService.instance?.updateReadingMode(mode)
        }
    }

    private fun setupFontSizeSlider() {
        val savedFontSize = prefs.getFloat("pref_font_size", 15f)
        binding.sliderFontSize.value = savedFontSize.coerceIn(10f, 24f)
        binding.tvFontSizeValue.text = "${savedFontSize.toInt()} sp"

        binding.sliderFontSize.addOnChangeListener { _, value, _ ->
            val intVal = value.toInt()
            binding.tvFontSizeValue.text = "$intVal sp"
            prefs.edit().putFloat("pref_font_size", value).apply()
            // If service is running, update live immediately!
            ScreenCaptureService.instance?.updateFontSize(value)
        }
    }

    private fun setupAutoDetectSwitch() {
        val isAutoDetect = prefs.getBoolean("pref_auto_detect_lang", false)
        binding.switchAutoDetectLang.isChecked = isAutoDetect
        updateLanguageSelectorState(isAutoDetect)

        binding.switchAutoDetectLang.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("pref_auto_detect_lang", isChecked).apply()
            updateLanguageSelectorState(isChecked)
            ScreenCaptureService.instance?.updateSelectedLanguage(resolveSelectedLanguageCode())
        }
    }

    private fun updateLanguageSelectorState(isAutoDetect: Boolean) {
        binding.spinnerSourceLang.isEnabled = !isAutoDetect
        binding.spinnerSourceLang.alpha = if (isAutoDetect) 0.45f else 1.0f
        binding.tvSourceLangLabel.alpha = if (isAutoDetect) 0.45f else 1.0f
    }

    private val refreshSession: () -> Unit = {
        updatePermissionStatuses()
        updateServiceButtonState()
    }
    private val grantObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refreshSession()
    }

    override fun onResume() {
        super.onResume()
        refreshSession()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::binding.isInitialized) refreshSession()
    }

    private fun scrollMode(): ScrollMode {
        val service = ComponentName(this, ScrollAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').any { ComponentName.unflattenFromString(it) == service }
        return ReadingSession.mode(enabled, ScrollAccessibilityService.isServiceRunning,
            prefs.getBoolean(ReadingSession.FOLLOW, true))
    }

    private fun setupLanguageSpinner() {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, languages)
        binding.spinnerSourceLang.adapter = adapter

        val savedLangIndex = prefs.getInt("pref_lang_index", 0)
        binding.spinnerSourceLang.setSelection(savedLangIndex)

        binding.spinnerSourceLang.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                prefs.edit().putInt("pref_lang_index", position).apply()
                ScreenCaptureService.instance?.updateSelectedLanguage(resolveSelectedLanguageCode())
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        })
    }

    private fun setupTopZoneSlider() {
        val savedTop = prefs.getInt("pref_top_zone", 14)
        binding.sliderTopZone.value = savedTop.toFloat()
        binding.tvTopZoneValue.text = "$savedTop%"

        binding.sliderTopZone.addOnChangeListener { _, value, _ ->
            val intVal = value.toInt()
            binding.tvTopZoneValue.text = "$intVal%"
            prefs.edit().putInt("pref_top_zone", intVal).apply()
            ScreenCaptureService.instance?.updateTopDeadZone(intVal)
        }
    }

    private fun setupGeminiInput() {
        binding.etGeminiKey.isEnabled = false
        lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) {
                val key = SecurePreferences.getGeminiApiKey(this@MainActivity)
                SecurePreferences.isKeystoreFunctional(this@MainActivity) to key
            }
            if (!state.first) {
                Toast.makeText(this@MainActivity, "Android Keystore unavailable", Toast.LENGTH_LONG).show()
                return@launch
            }
            binding.etGeminiKey.setText(state.second)
            binding.etGeminiKey.isEnabled = true
            var saveJob: Job? = null
            binding.etGeminiKey.doAfterTextChanged {
                saveJob?.cancel()
                val key = it?.toString()?.trim().orEmpty()
                saveJob = lifecycleScope.launch {
                    delay(600)
                    val success = withContext(Dispatchers.IO) {
                        SecurePreferences.saveGeminiApiKey(this@MainActivity, key)
                    }
                    if (!success) Toast.makeText(this@MainActivity, "Failed to save API key", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun setupButtons() {
        binding.btnGrantOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else {
                Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnGrantAccessibility.setOnClickListener {
            val mode = scrollMode()
            if (mode == ScrollMode.FOLLOWING || mode == ScrollMode.PAUSED) {
                val follow = mode == ScrollMode.PAUSED
                prefs.edit().putBoolean(ReadingSession.FOLLOW, follow).apply()
                ScrollAccessibilityService.instance?.setFollowing(follow)
                refreshSession()
                if (!follow || scrollMode() == ScrollMode.FOLLOWING) return@setOnClickListener
            }
            val label = getString(R.string.app_name)
            val message = if (mode == ScrollMode.DISCONNECTED)
                "خدمة $label مفعّلة لكن النظام فصلها. أوقفها ثم فعّلها من إمكانية الوصول."
            else "فعّل خدمة $label في إعدادات إمكانية الوصول."
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnToggleService.setOnClickListener {
            if (ScreenCaptureService.instance != null) {
                stopScreenCaptureService()
            } else {
                checkAndStartService()
            }
        }
    }

    private fun setupQuickPortalHub() {
        binding.btnTabPublicSites.setOnClickListener {
            isViewingPrivateVault = false
            refreshPortalSitesUi()
        }

        binding.btnTabPrivateVault.setOnClickListener {
            isViewingPrivateVault = !isViewingPrivateVault
            refreshPortalSitesUi()
        }

        binding.btnAddPortalSite.setOnClickListener {
            showAddPortalSiteDialog(defaultPrivate = isViewingPrivateVault)
        }

        binding.btnResumeLastSite.setOnClickListener {
            val last = QuickPortalManager.getLastVisited(prefs)
            if (last != null) {
                launchPortalSiteWithTranslator(last)
            }
        }

        refreshPortalSitesUi()
    }

    private fun refreshPortalSitesUi() {
        val density = resources.displayMetrics.density

        // Update Resume button visibility
        val lastVisited = QuickPortalManager.getLastVisited(prefs)
        if (lastVisited != null) {
            binding.btnResumeLastSite.visibility = View.VISIBLE
            binding.btnResumeLastSite.text = "⏮ متابعة: ${lastVisited.title}"
        } else {
            binding.btnResumeLastSite.visibility = View.GONE
        }

        // Highlight active tab
        if (isViewingPrivateVault) {
            binding.btnTabPrivateVault.setBackgroundColor(Color.parseColor("#FF5252"))
            binding.btnTabPrivateVault.setTextColor(Color.WHITE)
            binding.btnTabPublicSites.setBackgroundColor(Color.parseColor("#2D3139"))
            binding.btnTabPublicSites.setTextColor(Color.parseColor("#9DA5B4"))
        } else {
            binding.btnTabPublicSites.setBackgroundColor(Color.parseColor("#00E5FF"))
            binding.btnTabPublicSites.setTextColor(Color.parseColor("#121316"))
            binding.btnTabPrivateVault.setBackgroundColor(Color.parseColor("#2D3139"))
            binding.btnTabPrivateVault.setTextColor(Color.parseColor("#F0F2F5"))
        }

        val container = binding.portalSitesContainer
        container.removeAllViews()

        val sites: List<PortalSite> = if (isViewingPrivateVault) {
            val encPrefs = SecurePreferences.getEncryptedPrefs(this) ?: prefs
            QuickPortalManager.getPrivateVaultSites(encPrefs)
        } else {
            QuickPortalManager.getPublicSites(prefs)
        }

        if (sites.isEmpty() && isViewingPrivateVault) {
            val emptyView = TextView(this).apply {
                text = "🔒 الخزنة الخاصة (+18) فارغة حالياً.\nاضغط (➕ إضافة) لإضافة أي موقع مانهوا/مانجا خاصة أو لصق قائمة روابطك دفعة واحدة. جميع الروابط هنا مشفرة ومحفوظة محلياً فقط."
                setTextColor(Color.parseColor("#9DA5B4"))
                textSize = 12f
                setPadding((8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt())
            }
            container.addView(emptyView)
            return
        }

        // Render 2-column rows of site cards
        var rowLayout: LinearLayout? = null
        for (i in sites.indices) {
            if (i % 2 == 0) {
                rowLayout = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (i > 0) topMargin = (8 * density).toInt()
                    }
                }
                container.addView(rowLayout)
            }

            val site = sites[i]
            val card = createPortalSiteCardView(site, density, isLeftColumn = (i % 2 == 0))
            rowLayout?.addView(card)
        }

        // If odd number of items, add an invisible spacer to keep 2-column symmetry
        if (sites.size % 2 == 1 && rowLayout != null) {
            val spacer = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                    marginStart = (4 * density).toInt()
                }
            }
            rowLayout.addView(spacer)
        }
    }

    private fun createPortalSiteCardView(
        site: PortalSite,
        density: Float,
        isLeftColumn: Boolean
    ): View {
        val bgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12f * density
            setColor(if (site.isPrivateVault) Color.parseColor("#28191E") else Color.parseColor("#252830"))
            setStroke(
                (1 * density).toInt(),
                if (site.isPrivateVault) Color.parseColor("#FF5252") else Color.parseColor("#383E4C")
            )
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bgDrawable
            isClickable = true
            isFocusable = true
            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (isLeftColumn) {
                    marginEnd = (4 * density).toInt()
                } else {
                    marginStart = (4 * density).toInt()
                }
            }

            val titleView = TextView(context).apply {
                text = if (site.isPrivateVault) "🔞 ${site.title}" else "🌐 ${site.title}"
                setTextColor(Color.parseColor("#F0F2F5"))
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            val hostView = TextView(context).apply {
                val shortHost = site.url.substringAfter("://").substringBefore("/").removePrefix("www.")
                text = "${site.badgeText} • $shortHost"
                setTextColor(if (site.isPrivateVault) Color.parseColor("#FF8A80") else Color.parseColor("#00E5FF"))
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (3 * density).toInt(), 0, 0)
            }

            addView(titleView)
            addView(hostView)

            setOnClickListener {
                launchPortalSiteWithTranslator(site)
            }

            setOnLongClickListener {
                if (site.isBuiltIn) {
                    Toast.makeText(context, "موقع أساسي مدمج (${site.url})", Toast.LENGTH_SHORT).show()
                } else {
                    AlertDialog.Builder(context)
                        .setTitle("حذف الموقع")
                        .setMessage("هل تريد حذف '${site.title}' من القائمة؟")
                        .setPositiveButton("حذف") { _, _ ->
                            val targetPrefs = if (site.isPrivateVault) {
                                SecurePreferences.getEncryptedPrefs(context) ?: prefs
                            } else {
                                prefs
                            }
                            QuickPortalManager.removeCustomSite(targetPrefs, site.id, site.isPrivateVault)
                            refreshPortalSitesUi()
                            Toast.makeText(context, "تم حذف الموقع", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("إلغاء", null)
                        .show()
                }
                true
            }
        }
    }

    /**
     * Dialog to add a single site OR bulk-paste multiple URLs (e.g. user's favorite +18 manhwa sites)
     * with 1-click clipboard paste.
     */
    private fun showAddPortalSiteDialog(defaultPrivate: Boolean) {
        val density = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), (12 * density).toInt(), (20 * density).toInt(), (4 * density).toInt())
        }

        val etTitle = EditText(this).apply {
            hint = "اسم الموقع (اختياري - يُستنتج تلقائياً من الرابط)"
            inputType = InputType.TYPE_CLASS_TEXT
        }

        val etUrl = EditText(this).apply {
            hint = "الرابط (أو الصق عدة روابط كل رابط في سطر)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            maxLines = 5
        }

        val btnPasteClipboard = android.widget.Button(this).apply {
            text = "📋 لصق الرابط من الحافظة (Paste)"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                if (!clipText.isNullOrEmpty()) {
                    etUrl.setText(clipText)
                } else {
                    Toast.makeText(context, "الحافظة فارغة", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val cbMangaMode = CheckBox(this).apply {
            text = "فتح بنمط المانجا والمانهوا (Manga Mode)"
            isChecked = true
        }

        val cbPrivateVault = CheckBox(this).apply {
            text = "🔒 حفظ في الخزنة الخاصة المشفرة (+18 / خاص)"
            isChecked = defaultPrivate
        }

        container.addView(etTitle)
        container.addView(etUrl)
        container.addView(btnPasteClipboard)
        container.addView(cbMangaMode)
        container.addView(cbPrivateVault)

        AlertDialog.Builder(this)
            .setTitle("إضافة موقع أو مجموعة روابط")
            .setView(container)
            .setPositiveButton("حفظ") { _, _ ->
                val rawTitle = etTitle.text?.toString()?.trim().orEmpty()
                val rawUrlText = etUrl.text?.toString()?.trim().orEmpty()
                val mode = if (cbMangaMode.isChecked) "manga" else "novel"
                val isPrivate = cbPrivateVault.isChecked

                if (rawUrlText.isEmpty()) {
                    Toast.makeText(this, "الرجاء إدخال رابط صحيح", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                val targetPrefs = if (isPrivate) {
                    SecurePreferences.getEncryptedPrefs(this) ?: prefs
                } else {
                    prefs
                }

                val lines = rawUrlText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.size > 1) {
                    val count = QuickPortalManager.importBatchLinks(targetPrefs, rawUrlText, mode, isPrivate)
                    if (count > 0) {
                        isViewingPrivateVault = isPrivate
                        refreshPortalSitesUi()
                        Toast.makeText(this, "تم استيراد $count موقع بنجاح ✓", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "لم يتم العثور على روابط صالحة", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val added = QuickPortalManager.addCustomSite(
                        targetPrefs = targetPrefs,
                        title = rawTitle,
                        rawUrl = rawUrlText,
                        readingMode = mode,
                        isPrivateVault = isPrivate
                    )
                    if (added != null) {
                        isViewingPrivateVault = isPrivate
                        refreshPortalSitesUi()
                        Toast.makeText(this, "تمت إضافة ${added.title} ✓", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "صيغة الرابط غير صالحة", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    /**
     * Automatically switches Manga/Novel mode to match the site, ensures the floating translator
     * service is running (prompting for MediaProjection if not active yet), and opens the URL
     * directly in Brave Browser (or system default browser if Brave is not installed).
     */
    private fun launchPortalSiteWithTranslator(site: PortalSite) {
        // 1. Sync reading mode to the site's preferred mode (Manga vs Novel)
        if (site.readingMode == "manga") {
            binding.rbModeManga.isChecked = true
        } else {
            binding.rbModeNovel.isChecked = true
        }
        prefs.edit().putString("pref_reading_mode", site.readingMode).apply()
        ScreenCaptureService.instance?.updateReadingMode(site.readingMode)

        // 2. Save in Last Visited (only for non-private sites so private vault stays incognito!)
        if (!site.isPrivateVault) {
            QuickPortalManager.recordLastVisited(prefs, site.title, site.url, site.readingMode)
        }

        // 3. If translator service is already active, open browser immediately!
        if (ScreenCaptureService.instance != null) {
            openSiteInPreferredBrowser(site)
            return
        }

        // 4. Otherwise, start translator service first and auto-launch the site right after consent
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "الرجاء منح إذن النافذة العائمة أولاً لتشغيل المترجم فوق المتصفح", Toast.LENGTH_LONG).show()
            binding.btnGrantOverlay.performClick()
            return
        }

        pendingPortalSiteToLaunch = site
        checkAndStartService()
    }

    private fun openSiteInPreferredBrowser(site: PortalSite) {
        val uri = Uri.parse(site.url)
        val bravePackages = listOf(
            "com.brave.browser",
            "com.brave.browser_beta",
            "com.brave.browser_nightly"
        )

        for (pkg in bravePackages) {
            try {
                val braveIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (braveIntent.resolveActivity(packageManager) != null) {
                    startActivity(braveIntent)
                    showLaunchNotice("⚡ تم فتح ${site.title} في متصفح Brave مع تفعيل المترجم", Toast.LENGTH_SHORT)
                    return
                }
            } catch (_: Exception) {}
        }

        // Fallback to system default browser
        try {
            val defaultIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(defaultIntent)
            showLaunchNotice("⚡ جاري فتح ${site.title} مع تفعيل المترجم", Toast.LENGTH_SHORT)
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر فتح الرابط: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updatePermissionStatuses() {
        val hasOverlay = Settings.canDrawOverlays(this)

        if (hasOverlay) {
            binding.tvOverlayStatus.text = "✓ الظهور فوق التطبيقات: مفعّل"
            binding.tvOverlayStatus.setTextColor(Color.parseColor("#00E676"))
            binding.btnGrantOverlay.isEnabled = false
            binding.btnGrantOverlay.text = "مفعّل"
        } else {
            binding.tvOverlayStatus.text = "• الظهور فوق التطبيقات: غير مفعّل"
            binding.tvOverlayStatus.setTextColor(Color.parseColor("#FF5252"))
            binding.btnGrantOverlay.isEnabled = true
            binding.btnGrantOverlay.text = "السماح"
        }

        val mode = scrollMode()
        val (status, action) = when (mode) {
            ScrollMode.FOLLOWING -> "✓ متابعة التمرير متصلة" to "إيقاف"
            ScrollMode.PAUSED -> "متابعة التمرير متوقفة باختيارك" to "متابعة"
            ScrollMode.DISCONNECTED -> "الخدمة مفعّلة لكن مفصولة. أوقفها ثم فعّلها في النظام." to "إصلاح"
            ScrollMode.OFF -> "متابعة التمرير غير مفعّلة" to "تفعيل"
        }
        binding.tvAccessibilityStatus.text = status
        binding.tvAccessibilityStatus.setTextColor(Color.parseColor(when (mode) {
            ScrollMode.FOLLOWING -> "#00E676"
            ScrollMode.DISCONNECTED -> "#FFB74D"
            else -> "#9DA5B4"
        }))
        binding.btnGrantAccessibility.text = action
    }

    private fun updateServiceButtonState() {
        val hint = when (scrollMode()) {
            ScrollMode.DISCONNECTED -> "خدمة التمرير مفصولة، افتح الإعدادات لإصلاحها"
            ScrollMode.FOLLOWING -> ""
            else -> "ترجمة يدوية بعد التمرير بلمسة على الزر العائم"
        }
        if (ScreenCaptureService.instance != null) {
            binding.btnToggleService.text = "إيقاف المترجم العائم"
            binding.tvHomeStatus.text = hint.ifBlank { "خدمة الترجمة تعمل" }
            binding.btnToggleService.setBackgroundColor(Color.parseColor("#FF8A80"))
        } else {
            binding.btnToggleService.text = "تشغيل المترجم العائم"
            binding.tvHomeStatus.text = when {
                !Settings.canDrawOverlays(this) -> "اسمح بالظهور فوق التطبيقات أولًا"
                hint.isNotEmpty() -> hint
                else -> "جاهز. تأكيد مشاركة الشاشة مطلوب لكل جلسة"
            }
            binding.btnToggleService.setBackgroundColor(Color.parseColor("#B392FF"))
        }
    }

    private fun checkAndStartService() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "اسمح بالظهور فوق التطبيقات أولًا", Toast.LENGTH_SHORT).show()
            binding.btnGrantOverlay.performClick()
            return
        }

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpManager.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            mpManager.createScreenCaptureIntent()
        }
        mediaProjectionLauncher.launch(captureIntent)
    }

    private fun startScreenCaptureService(resultCode: Int, data: Intent) {
        val langCode = resolveSelectedLanguageCode()
        val topZone = binding.sliderTopZone.value.toInt()
        val fontSize = binding.sliderFontSize.value
        val readingMode = if (binding.rbModeManga.isChecked) "manga" else "novel"

        val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_START
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_DATA, data)
            putExtra(ScreenCaptureService.EXTRA_TOP_DEAD_ZONE, topZone)
            putExtra(ScreenCaptureService.EXTRA_BOTTOM_DEAD_ZONE, 7)
            putExtra(ScreenCaptureService.EXTRA_LANG, langCode)
            putExtra(ScreenCaptureService.EXTRA_FONT_SIZE, fontSize)
            putExtra(ScreenCaptureService.EXTRA_READING_MODE, readingMode)
        }

        startForegroundService(serviceIntent)

        showLaunchNotice("تم تشغيل المترجم! يمكنك الآن فتح تطبيق المانجا واستخدام الزر العائم للترجمة", Toast.LENGTH_LONG)

        binding.root.postDelayed({
            updateServiceButtonState()
        }, 500)
    }

    private fun stopScreenCaptureService() {
        val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        startService(serviceIntent)

        binding.root.postDelayed({
            updateServiceButtonState()
        }, 300)
    }
}

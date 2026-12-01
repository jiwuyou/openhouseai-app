package com.wuxianpi.openhouse.feature

import android.content.ClipData
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import com.wuxianpi.openhouse.core.HostEdition
import com.wuxianpi.openhouse.core.ProductRoute
import com.wuxianpi.openhouse.core.StartupTarget
import com.wuxianpi.openhouse.core.registry.OpenHouseBuiltins
import com.wuxianpi.openhouse.core.registry.OpenHouseComponent
import com.wuxianpi.openhouse.core.workspace.ComponentServiceSummary
import com.wuxianpi.openhouse.core.workspace.ComponentWebResolution
import com.wuxianpi.openhouse.core.workspace.WorkspaceCatalog
import com.wuxianpi.openhouse.core.workspace.WorkspaceDestination
import com.wuxianpi.openhouse.core.rescue.RescueControlProtocol
import com.wuxianpi.openhouse.core.rescue.RescueControlStateStore
import com.wuxianpi.openhouse.core.rescue.RescueProcessState
import com.wuxianpi.openhouse.feature.desktop.DesktopCatalog
import com.wuxianpi.openhouse.feature.desktop.DesktopComponent
import com.wuxianpi.openhouse.feature.desktop.DesktopIconOverride
import com.wuxianpi.openhouse.feature.desktop.DesktopLayoutState
import com.wuxianpi.openhouse.feature.desktop.DesktopLayoutStore
import com.wuxianpi.openhouse.feature.desktop.ui.DesktopUiEntry
import com.wuxianpi.openhouse.feature.desktop.ui.OpenHouseDesktopView
import com.wuxianpi.openhouse.feature.pages.BuiltInPageRegistry
import com.wuxianpi.openhouse.feature.pages.CustomPage
import com.wuxianpi.openhouse.feature.pages.ResolverSource
import com.wuxianpi.openhouse.feature.workspace.CollapsibleWebToolbarController
import com.wuxianpi.openhouse.feature.workspace.EmbeddedWebPagePool
import com.wuxianpi.openhouse.feature.workspace.WorkspacePreferenceStore
import com.wuxianpi.openhouse.feature.workspace.WorkspaceContent
import com.wuxianpi.openhouse.feature.workspace.WorkspaceNavigator
import com.wuxianpi.openhouse.feature.workspace.WorkspaceSidebar
import com.wuxianpi.openhouse.feature.workspace.WorkspaceWebMountGate

class OpenHouseActivity : AppCompatActivity() {
    private lateinit var drawer: DrawerLayout
    private lateinit var content: FrameLayout
    private lateinit var titleGroup: View
    private lateinit var title: TextView
    private lateinit var setupAttentionView: TextView
    private lateinit var doneEditing: Button
    private lateinit var setCurrentHome: Button
    private lateinit var openBrowser: ImageButton
    private lateinit var pageActions: ImageButton
    private lateinit var returnSmallApp: Button
    private lateinit var closeWebPage: Button
    private lateinit var collapseWebToolbar: Button
    private lateinit var controlWeb: Button
    private lateinit var host: OpenHouseFeatureHost
    private lateinit var layoutStore: DesktopLayoutStore
    private lateinit var startupStore: StartupRouteStore
    private lateinit var workspacePreferences: WorkspacePreferenceStore
    private lateinit var residency: DesktopResidencyController
    private lateinit var workspaceSidebar: WorkspaceSidebar
    private lateinit var webPagePool: EmbeddedWebPagePool
    private lateinit var webToolbarController: CollapsibleWebToolbarController
    private lateinit var floatingWindowStore: FloatingWindowStore
    private lateinit var floatingWebViewHost: FloatingWebViewHost
    private lateinit var pageRefreshDrawer: PageRefreshDrawerController
    private lateinit var webFileChooserController: WebFileChooserController
    private lateinit var firstUseGuideOverlay: FirstUseGuideOverlay
    private lateinit var pageRegistry: BuiltInPageRegistry
    private val workspaceNavigator = WorkspaceNavigator()
    private val retainedContents = LinkedHashMap<String, WorkspaceContent>()
    private val webMountGate = WorkspaceWebMountGate()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeWorkspaceContent: WorkspaceContent? = null
    private var desktopView: OpenHouseDesktopView? = null
    private var layoutState: DesktopLayoutState? = null
    private var components: List<DesktopComponent> = emptyList()
    private var registryComponents: List<OpenHouseComponent> = emptyList()
    private var currentRoute = ProductRoute.DESKTOP
    private var bindingPage = false
    private var released = false
    private var lastRegistryRefreshAt = 0L
    private var rescueState = RescueProcessState.NOT_RUNNING
    private var rescueStateReceiverRegistered = false
    private var componentServiceStates: Map<String, ComponentServiceSummary> = emptyMap()
    private var pendingServiceActionIds: Set<String> = emptySet()
    private var pendingComponentTabSelection: Pair<String, Int>? = null
    private var drawerVisible = false
    private var serviceRefreshGeneration = 0L
    private var setupAttention: OpenHouseSetupAttention? = null
    private var webToolbarMode = false
    private var returnToSmallAppUrl: String? = null
    private var pendingDeepSeekRechargeChooser = false

    private val servicePoll = Runnable {
        if (drawerVisible) refreshSidebarServiceStates()
    }

    private val rescueStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != RescueControlProtocol.ACTION_STATE_CHANGED) return
            refreshRescueState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_open_house)
        host = OpenHouseFeatureHosts.from(this)
        registerRescueStateReceiver()
        layoutStore = DesktopLayoutStore(this)
        startupStore = StartupRouteStore(this)
        startupStore.initializeFirstUseHomeForNewInstall()
        workspacePreferences = WorkspacePreferenceStore(this)
        pageRegistry = BuiltInPageRegistry(this)
        floatingWindowStore = FloatingWindowStore(this)
        residency = DesktopResidencyController(DesktopResidencyController.MainThreadScheduler()) {
            releaseDesktopAndFinish()
        }
        bindViews()
        floatingWebViewHost = FloatingWebViewHost(
            context = this,
            parent = findViewById(R.id.oh_page_host),
            store = floatingWindowStore,
            callbacks = object : FloatingWebViewHost.Callbacks {
                override fun onBrowser(url: String) = openExternalUri(Uri.parse(url))
            },
        )
        refreshSetupAttention()
        bindNavigation()
        refreshComponents()
        showDesktop()

        if (savedInstanceState == null) {
            content.post(::applyInitialNavigation)
            content.post(::showApkResourceOfferIfNeeded)
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val componentId = intent.getStringExtra(OpenHouseFeature.EXTRA_STARTUP_COMPONENT_ID)
            ?.takeIf(String::isNotBlank)
        when {
            componentId != null -> openComponentAfterRefresh(componentId)
            else -> parseRoute(intent.getStringExtra(OpenHouseFeature.EXTRA_STARTUP_ROUTE))?.let(::openRoute)
        }
        requestDesktopRefresh(force = true)
    }

    override fun onStart() {
        super.onStart()
        residency.onReturn()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    override fun onResume() {
        super.onResume()
        refreshRescueState()
        refreshSetupAttention()
        if (::firstUseGuideOverlay.isInitialized) firstUseGuideOverlay.refreshStatus()
        if (workspaceNavigator.current is WorkspaceDestination.Component && !webMountGate.isPending) webPagePool.onResume()
        else activeWorkspaceContent?.onResume()
        floatingWebViewHost.onResume()
        // Installation flows and external app setup return here while this Activity stays alive.
        requestDesktopRefresh()
    }

    override fun onPause() {
        activeWorkspaceContent?.onPause()
        webPagePool.onPause()
        floatingWebViewHost.onPause()
        super.onPause()
    }

    override fun onStop() {
        if (!isFinishing && !released) residency.onLeave(startupStore.keepDesktopResident())
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(servicePoll)
        if (rescueStateReceiverRegistered) {
            runCatching { unregisterReceiver(rescueStateReceiver) }
            rescueStateReceiverRegistered = false
        }
        residency.onDestroy()
        pageRegistry.close()
        floatingWebViewHost.dispose()
        webFileChooserController.cancelWebFileChooser()
        releaseDesktopResources()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        webPagePool.onTrimMemory(level)
        retainedContents.values.toSet().forEach { it.onTrimMemory(level) }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            trimRetainedContents(keep = 1)
        }
        super.onTrimMemory(level)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::pageRefreshDrawer.isInitialized && pageRefreshDrawer.handleBackPressed()) {
            return
        }
        if (drawer.isDrawerOpen(GravityCompat.START)) {
            drawer.closeDrawer(GravityCompat.START)
            return
        }
        if (::floatingWebViewHost.isInitialized && floatingWebViewHost.isOpen) {
            floatingWebViewHost.close()
            updateWebToolbarActions()
            return
        }
        desktopView?.takeIf { it.isEditMode() }?.let {
            it.setEditMode(false)
            return
        }
        if (workspaceNavigator.current is WorkspaceDestination.Component && webMountGate.cancelPendingForBack()) {
            showDesktop()
            return
        }
        if (webPagePool.canGoBack() && workspaceNavigator.current is WorkspaceDestination.Component) {
            webPagePool.goBack()
            return
        }
        if (activeWorkspaceContent?.onBackPressed() == true) return
        if (workspaceNavigator.current != WorkspaceDestination.Desktop) {
            showDesktop()
            return
        }
        super.onBackPressed()
    }

    private fun bindViews() {
        drawer = findViewById(R.id.oh_drawer)
        content = findViewById(R.id.oh_content)
        titleGroup = findViewById(R.id.oh_title_group)
        title = findViewById(R.id.oh_title)
        setupAttentionView = findViewById(R.id.oh_setup_attention)
        doneEditing = findViewById(R.id.oh_done_editing)
        setCurrentHome = findViewById(R.id.oh_set_current_home)
        openBrowser = findViewById(R.id.oh_top_open_browser)
        pageActions = findViewById(R.id.oh_top_page_actions)
        returnSmallApp = findViewById(R.id.oh_top_return_small_app)
        closeWebPage = findViewById(R.id.oh_top_close_page)
        collapseWebToolbar = findViewById(R.id.oh_top_collapse)
        controlWeb = findViewById(R.id.oh_top_control)
        findViewById<TextView>(R.id.oh_edition).setText(editionLabel(host.edition()))
        workspaceSidebar = WorkspaceSidebar(
            context = this,
            container = findViewById(R.id.oh_workspace_apps),
            onSelected = ::openWorkspaceDestination,
            onCloseRescue = ::requestRescueShutdown,
            onPinnedChanged = { entry, pinned ->
                workspacePreferences.setPinned(entry.component, pinned)
                bindWorkspaceSidebar()
            },
            onServiceRunningChanged = { entry, running ->
                setComponentServicesRunning(entry.component, running)
            },
        )
        webFileChooserController = WebFileChooserController(this)
        webPagePool = EmbeddedWebPagePool(this, workspaceWebCallbacks(), webFileChooserController)
        firstUseGuideOverlay = FirstUseGuideOverlay(
            this,
            object : FirstUseGuideOverlay.Callbacks {
                override fun openDeepSeekLogin() = openDeepSeekApiKeysPage()
                override fun openDeepSeekApiKeys() = openDeepSeekApiKeysPage()
                override fun openDeepSeekUsage() = openDeepSeekUsagePage()
                override fun openDeepSeekRecharge() = openDeepSeekRechargePage()
                override fun openRescue() {
                    firstUseGuideOverlay.hide()
                    host.launchRescueAccountLogin(this@OpenHouseActivity)
                }
                override fun isBackgroundRunningAllowed(): Boolean = isIgnoringBatteryOptimizations()
                override fun requestBackgroundRunning() {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || isIgnoringBatteryOptimizations()) {
                        firstUseGuideOverlay.refreshStatus()
                        return
                    }
                    val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    runCatching { startActivity(request) }
                        .onFailure {
                            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                                .onFailure {
                                    Toast.makeText(this@OpenHouseActivity, "无法打开系统电池优化设置；仍可继续前台使用。", Toast.LENGTH_LONG).show()
                                }
                        }
                }
                override fun onDismissGuide() = Unit
            },
        )
        findViewById<FrameLayout>(R.id.oh_first_use_guide_host).addView(
            firstUseGuideOverlay,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        pageRefreshDrawer = PageRefreshDrawerController(drawer, webPagePool)
        webToolbarController = CollapsibleWebToolbarController(
            context = this,
            pageHost = findViewById(R.id.oh_page_host),
            toolbar = findViewById(R.id.oh_top_bar),
            bubble = findViewById(R.id.oh_top_bar_bubble),
        ) {
            openNavigationDrawer()
        }
        findViewById<Button>(R.id.oh_open_drawer).setOnClickListener { openNavigationDrawer() }
        findViewById<Button>(R.id.oh_top_desktop).setOnClickListener { showDesktop() }
        setupAttentionView.setOnClickListener {
            if (setupAttention == OpenHouseSetupAttention.FIRST_INSTALL) {
                openComponentAfterRefresh(MANUAL_PAGE_ID)
            } else {
                showManualPicker()
            }
        }
        findViewById<Button>(R.id.oh_close_drawer).setOnClickListener { drawer.closeDrawer(GravityCompat.START) }
        setCurrentHome.setOnClickListener { setCurrentDestinationAsHome() }
        openBrowser.setOnClickListener { showWebPresentationMenu() }
        pageActions.setOnClickListener { pageRefreshDrawer.open() }
        returnSmallApp.setOnClickListener { refreshOrReturnToSmallApp() }
        closeWebPage.setOnClickListener { closeCurrentWebPage() }
        collapseWebToolbar.setOnClickListener {
            webToolbarController.collapse()
            Toast.makeText(this, "顶部栏已收起，点击悬浮按钮可恢复。", Toast.LENGTH_SHORT).show()
        }
        controlWeb.setOnClickListener {
            webPagePool.activeArgs?.let { args -> host.launchComponentControl(this, args) }
        }
        doneEditing.setOnClickListener { desktopView?.setEditMode(false) }
        drawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                if (drawerView.id != R.id.oh_navigation_drawer) return
                drawerVisible = true
                updateSetCurrentHomeButton()
                refreshSidebarServiceStates()
            }

            override fun onDrawerClosed(drawerView: View) {
                if (drawerView.id != R.id.oh_navigation_drawer) return
                drawerVisible = false
                serviceRefreshGeneration++
                mainHandler.removeCallbacks(servicePoll)
            }
        })
    }

    private fun bindNavigation() {
        findViewById<View>(R.id.oh_nav_desktop).setOnClickListener { openRoute(ProductRoute.DESKTOP) }
        findViewById<View>(R.id.oh_nav_terminal).setOnClickListener {
            drawer.closeDrawer(GravityCompat.START)
            host.launchTerminal(this)
        }
        findViewById<View>(R.id.oh_nav_files).setOnClickListener {
            drawer.closeDrawer(GravityCompat.START)
            host.launchFiles(this)
        }
        findViewById<View>(R.id.oh_nav_service).setOnClickListener { openRoute(ProductRoute.SERVICE_CONTROL) }
        findViewById<View>(R.id.oh_nav_settings).setOnClickListener { openRoute(ProductRoute.SETTINGS) }
        findViewById<View>(R.id.oh_nav_service).isEnabled = host.capabilities().supports(ProductRoute.SERVICE_CONTROL)
    }

    private fun openNavigationDrawer() {
        if (::pageRefreshDrawer.isInitialized) pageRefreshDrawer.close()
        drawer.openDrawer(GravityCompat.START)
    }

    private fun applyInitialNavigation() {
        val explicitComponent = intent.getStringExtra(OpenHouseFeature.EXTRA_STARTUP_COMPONENT_ID)
            ?.takeIf(String::isNotBlank)
        if (explicitComponent != null) {
            openComponentAfterRefresh(explicitComponent)
            return
        }
        parseRoute(intent.getStringExtra(OpenHouseFeature.EXTRA_STARTUP_ROUTE))?.let { route ->
            openRoute(route)
            return
        }
        when (startupStore.selection()) {
            StartupSelection.Desktop -> Unit
            is StartupSelection.Route -> openWorkspaceDestination(
                startupStore.resolveDestination(registryComponents, host.capabilities()),
            )
            StartupSelection.Automatic, StartupSelection.LastPage, is StartupSelection.Component ->
                requestDesktopRefresh(force = true) {
                    openWorkspaceDestination(
                        startupStore.resolveDestination(registryComponents, host.capabilities()),
                    )
                }
        }
    }

    private fun openComponentAfterRefresh(componentId: String) {
        val destination = runCatching { WorkspaceDestination.Component(componentId) }.getOrNull() ?: return
        if (findWorkspaceComponent(destination.normalizedComponentId) != null) {
            openWorkspaceDestination(destination)
            return
        }
        requestDesktopRefresh(force = true) {
            if (findWorkspaceComponent(destination.normalizedComponentId) != null) {
                openWorkspaceDestination(destination)
            } else {
                showDesktop()
            }
        }
    }

    private fun refreshComponents() {
        val unique = linkedMapOf<String, OpenHouseComponent>()
        (host.desktopComponents() + pageRegistry.components()).forEach { component ->
            unique.putIfAbsent(WorkspaceDestination.normalizeId(component.id), component)
        }
        registryComponents = unique.values.toList()
        components = DesktopCatalog.merge(registryComponents, host.capabilities())
        layoutState = layoutStore.merge(components)
        bindWorkspaceSidebar()
        updateSetCurrentHomeButton()
    }

    private fun bindWorkspaceSidebar() {
        val entries = workspaceEntries()
        val pinned = entries.asSequence()
            .filter { workspacePreferences.isPinned(it.component) }
            .mapTo(linkedSetOf()) { WorkspaceDestination.normalizeId(it.component.id) }
        workspaceSidebar.bind(
            entries,
            rescueState,
            pinned,
            componentServiceStates,
            pendingServiceActionIds,
        )
    }

    private fun refreshSidebarServiceStates() {
        if (!drawerVisible) return
        mainHandler.removeCallbacks(servicePoll)
        val entries = workspaceEntries()
        val generation = ++serviceRefreshGeneration
        host.loadComponentServiceStates(entries.map { it.component }) { loaded ->
            runOnUiThread {
                if (!drawerVisible || generation != serviceRefreshGeneration || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                componentServiceStates = loaded.entries.associate { (id, summary) ->
                    WorkspaceDestination.normalizeId(id) to summary
                }
                bindWorkspaceSidebar()
                if (componentServiceStates.values.any { it.state.isTransitioning() }) {
                    mainHandler.postDelayed(servicePoll, SERVICE_STATE_POLL_MS)
                }
            }
        }
    }

    private fun workspaceEntries() = WorkspaceCatalog.applications(
        registryComponents.filterNot { component ->
            pageRegistry.isManagedPage(component.id) &&
                layoutState?.find(component.id)?.hidden == true
        },
        host.capabilities(),
    )

    private fun setComponentServicesRunning(component: OpenHouseComponent, running: Boolean) {
        val id = WorkspaceDestination.normalizeId(component.id)
        if (id in pendingServiceActionIds) return
        pendingServiceActionIds = pendingServiceActionIds + id
        bindWorkspaceSidebar()
        host.setComponentServicesRunning(component, running) { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                pendingServiceActionIds = pendingServiceActionIds - id
                Toast.makeText(
                    this,
                    if (result.success) {
                        if (running) "${component.title} 服务已启动。" else "${component.title} 服务已关闭。"
                    } else {
                        result.message.ifBlank { "服务操作失败。" }
                    },
                    if (result.success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                ).show()
                if (result.success && !running &&
                    workspaceNavigator.current == WorkspaceDestination.Component(component.id)
                ) {
                    webPagePool.reloadActive()
                }
                if (drawerVisible) refreshSidebarServiceStates()
                else if (result.success) componentServiceStates = componentServiceStates - id
                bindWorkspaceSidebar()
            }
        }
    }

    private fun setCurrentDestinationAsHome() {
        val destination = workspaceNavigator.current
        if (!isHomeEligible(destination)) {
            Toast.makeText(this, "当前页面不能设为主页。", Toast.LENGTH_SHORT).show()
            return
        }
        startupStore.setHomeDestination(destination)
        updateSetCurrentHomeButton()
        Toast.makeText(this, "已将当前页面设为主页。", Toast.LENGTH_SHORT).show()
    }

    private fun updateSetCurrentHomeButton() {
        if (!::setCurrentHome.isInitialized || !::startupStore.isInitialized) return
        val destination = workspaceNavigator.current
        val eligible = isHomeEligible(destination)
        val fixedSelection = startupStore.selection() != StartupSelection.LastPage
        val isCurrent = eligible && fixedSelection &&
            startupStore.resolveDestination(registryComponents, host.capabilities()) == destination
        setCurrentHome.isEnabled = eligible && !isCurrent
        setCurrentHome.alpha = if (setCurrentHome.isEnabled) 1f else 0.55f
        setCurrentHome.text = when {
            !eligible -> "当前页面不能设为主页"
            isCurrent -> "当前页已是主页"
            else -> getString(R.string.oh_set_current_home)
        }
    }

    private fun isHomeEligible(destination: WorkspaceDestination): Boolean = when (destination) {
        WorkspaceDestination.Desktop -> true
        is WorkspaceDestination.Component ->
            destination.normalizedComponentId != FIRST_USE_COMPONENT_ID &&
                findWorkspaceComponent(destination.normalizedComponentId) != null
        is WorkspaceDestination.Route -> destination.route == ProductRoute.BASIC || destination.route == ProductRoute.ADVANCED
    }

    private fun refreshRescueState() {
        val nextState = RescueControlStateStore.read(applicationContext).effectiveState
        if (nextState == rescueState) return
        rescueState = nextState
        if (::workspaceSidebar.isInitialized) workspaceSidebar.setRescueState(nextState)
    }

    private fun requestRescueShutdown() {
        if (!rescueState.isRunningLike()) return
        rescueState = RescueProcessState.STOPPING
        workspaceSidebar.setRescueState(rescueState)
        sendBroadcast(
            RescueControlProtocol.createShutdownIntent(
                this,
                RescueControlProtocol.SHUTDOWN_REASON_USER,
            )
        )
        content.postDelayed(::refreshRescueState, RESCUE_SHUTDOWN_RECHECK_MS)
    }

    private fun registerRescueStateReceiver() {
        if (rescueStateReceiverRegistered) return
        val filter = IntentFilter(RescueControlProtocol.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(rescueStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(rescueStateReceiver, filter)
        }
        rescueStateReceiverRegistered = true
        refreshRescueState()
    }

    private fun showApkResourceOfferIfNeeded() {
        if (isFinishing || isDestroyed) return
        // The first-use app is the onboarding surface. Do not cover it with
        // the legacy APK-resource dialog; the attention banner remains
        // available after the user visits the desktop or another page.
        if (workspaceNavigator.current == WorkspaceDestination.Component(FIRST_USE_COMPONENT_ID)) return
        val attention = host.setupAttention() ?: return
        val firstInstall = attention == OpenHouseSetupAttention.FIRST_INSTALL
        AlertDialog.Builder(this)
            .setTitle(if (firstInstall) {
                getString(R.string.oh_first_install_incomplete_title)
            } else {
                "APK 更新待检查"
            })
            .setMessage(
                if (firstInstall) {
                    getString(R.string.oh_first_install_incomplete_message)
                } else {
                    "检测到 APK 已安装或更新。请前往维修助手确认 Android 私有连接，" +
                        "不会自动更新 WuxianPi 或 Termux 运行资源。\n\n" +
                        "选择下次提醒后，仍可点击顶部提示继续。"
                }
            )
            .setPositiveButton(if (firstInstall) {
                getString(R.string.oh_view_manual)
            } else {
                "前往维修助手检查更新"
            }) { _, _ ->
                if (firstInstall) {
                    openComponentAfterRefresh(MANUAL_PAGE_ID)
                } else {
                    host.launchSetupAttention(this, attention)
                }
            }
            .setNegativeButton(R.string.oh_remind_next_time, null)
            .setNeutralButton(R.string.oh_do_not_remind) { _, _ ->
                host.dismissCurrentApkResourceOffer()
                refreshSetupAttention()
                Toast.makeText(this, "已关闭当前 APK 提醒，未修改安装状态。", Toast.LENGTH_LONG).show()
            }
            .show()
    }

    private fun refreshSetupAttention() {
        if (!::setupAttentionView.isInitialized) return
        setupAttention = host.setupAttention()
        val text = when (setupAttention) {
            OpenHouseSetupAttention.FIRST_INSTALL ->
                getString(R.string.oh_setup_attention_first_install)
            OpenHouseSetupAttention.RESOURCE_UPDATE ->
                getString(R.string.oh_setup_attention_resource_update)
            OpenHouseSetupAttention.GENERIC ->
                getString(R.string.oh_setup_attention_generic)
            null ->
                getString(R.string.oh_manual_hint)
        }
        setupAttentionView.text = text
        setupAttentionView.contentDescription = text
        updateSetupAttentionVisibility()
    }

    private fun updateSetupAttentionVisibility() {
        setupAttentionView.visibility = when {
            webToolbarMode -> View.GONE
            workspaceNavigator.current == WorkspaceDestination.Desktop && startupStore.showManualHint() -> View.VISIBLE
            else -> View.INVISIBLE
        }
    }

    private fun showManualPicker() {
        AlertDialog.Builder(this)
            .setTitle(R.string.oh_manual_online)
            .setMessage(R.string.oh_manual_picker_message)
            .setPositiveButton(R.string.oh_manual_online) { _, _ ->
                openComponentAfterRefresh(MANUAL_PAGE_ID)
            }
            .setNeutralButton(R.string.oh_manual_offline) { _, _ -> showOfflineManual() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showOfflineManual() {
        val manual = android.webkit.WebView(this).apply {
            settings.javaScriptEnabled = false
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(560))
            loadUrl(OFFLINE_MANUAL_URL)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.oh_manual_offline)
            .setView(manual)
            .setPositiveButton("关闭", null)
            .create()
        dialog.setOnDismissListener {
            manual.stopLoading()
            manual.destroy()
        }
        dialog.show()
    }

    private fun requestDesktopRefresh(
        force: Boolean = false,
        onComplete: (() -> Unit)? = null,
    ) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastRegistryRefreshAt < REGISTRY_REFRESH_DEBOUNCE_MS) {
            onComplete?.invoke()
            return
        }
        lastRegistryRefreshAt = now
        host.refreshDesktopComponents {
            pageRegistry.refreshAsync(force) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    refreshComponents()
                    when (val destination = workspaceNavigator.current) {
                        WorkspaceDestination.Desktop -> bindDesktopState()
                        is WorkspaceDestination.Component -> {
                            findWorkspaceComponent(destination.normalizedComponentId)
                                ?.let(::openWorkspaceComponent) ?: showDesktop()
                        }
                        is WorkspaceDestination.Route -> Unit
                    }
                    onComplete?.invoke()
                }
            }
        }
    }

    private fun openWorkspaceDestination(destination: WorkspaceDestination) {
        when (destination) {
            WorkspaceDestination.Desktop -> showDesktop()
            is WorkspaceDestination.Route -> openRoute(destination.route)
            is WorkspaceDestination.Component -> {
                findWorkspaceComponent(destination.normalizedComponentId)
                    ?.let(::openWorkspaceComponent) ?: showDesktop()
            }
        }
        updateSetCurrentHomeButton()
    }

    private fun findWorkspaceComponent(normalizedId: String): OpenHouseComponent? =
        if (normalizedId == FIRST_USE_COMPONENT_ID) {
            OpenHouseBuiltins.components().firstOrNull { it.id == FIRST_USE_COMPONENT_ID }
        } else registryComponents.firstOrNull { component ->
            component.visible && component.hasEntry() &&
                WorkspaceDestination.normalizeId(component.id) == normalizedId
        }

    private fun openRoute(route: ProductRoute) {
        drawer.closeDrawer(GravityCompat.START)
        when (route) {
            ProductRoute.DESKTOP -> showDesktop()
            ProductRoute.BASIC, ProductRoute.ADVANCED -> showEmbeddedRoute(route)
            ProductRoute.REPAIR -> host.launchAiMode(this, route)
            ProductRoute.SERVICE_CONTROL -> host.launchServiceControl(this)
            ProductRoute.PERMISSIONS -> host.launchHostRoute(this, route)
            ProductRoute.SETTINGS -> showSettings()
            ProductRoute.ABOUT -> showAbout()
            else -> host.launchHostRoute(this, route)
        }
    }

    private fun showDesktop() {
        if (::firstUseGuideOverlay.isInitialized) firstUseGuideOverlay.hide()
        if (::pageRefreshDrawer.isInitialized) pageRefreshDrawer.close()
        webMountGate.cancel()
        workspaceNavigator.navigate(WorkspaceDestination.Desktop)
        currentRoute = ProductRoute.DESKTOP
        startupStore.recordLast(WorkspaceDestination.Desktop)
        title.setText(R.string.oh_desktop)
        doneEditing.visibility = View.GONE
        setWebToolbarMode(false)
        pauseWorkspaceContent()
        webPagePool.onPause()
        content.removeAllViews()
        refreshComponents()

        val state = layoutState ?: layoutStore.merge(components)
        val view = OpenHouseDesktopView(this).apply {
            setGridSize(3, 4)
            setCallbacks(object : OpenHouseDesktopView.Callbacks {
                override fun onOpen(entry: DesktopUiEntry) = openDesktopEntry(entry)
                override fun onEdit(entry: DesktopUiEntry) = showEditDialog(entry.id)
                override fun onMove(entry: DesktopUiEntry, fromSlot: Int, toSlot: Int) {
                    layoutState = layoutStore.moveToSlot(components, entry.id, toSlot)
                    bindDesktopState()
                }
                override fun onPageChanged(pageIndex: Int, pageCount: Int) {
                    if (!bindingPage) layoutState = layoutStore.saveCurrentPage(components, pageIndex)
                }
                override fun onBlankLongPress() = setEditMode(true)
                override fun onEditModeChanged(editMode: Boolean) {
                    doneEditing.visibility = if (editMode) View.VISIBLE else View.GONE
                }
            })
        }
        desktopView = view
        content.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = Gravity.TOP })
        bindDesktopState(state)
        updateSetCurrentHomeButton()
        requestDesktopRefresh()
    }

    private fun showEmbeddedRoute(route: ProductRoute) {
        webMountGate.cancel()
        val destination = WorkspaceDestination.forRoute(route)
        startupStore.recordLast(destination)
        val existing = retainedContents.remove(destination.stableKey)?.also {
            retainedContents[destination.stableKey] = it
        }
        val workspaceContent = existing ?: host.createEmbeddedContent(this, destination)?.also {
            retainedContents[destination.stableKey] = it
        }
        if (workspaceContent == null) {
            host.launchAiMode(this, route)
            return
        }

        workspaceNavigator.navigate(destination)
        currentRoute = route
        title.text = routeTitle(route)
        doneEditing.visibility = View.GONE
        setWebToolbarMode(false)
        desktopView = null
        webPagePool.onPause()
        attachWorkspaceContent(workspaceContent)
        trimRetainedContents(keep = MAX_RETAINED_NATIVE_CONTENTS)
        updateSetCurrentHomeButton()
    }

    private fun bindDesktopState(state: DesktopLayoutState? = layoutState) {
        val desktop = desktopView ?: return
        val value = state ?: return
        bindingPage = true
        try {
            desktop.setEntries(value.entries.map(DesktopUiEntry::from))
            desktop.setCurrentPage(value.currentPage, false)
        } finally {
            bindingPage = false
        }
    }

    private fun setEditMode(enabled: Boolean) {
        desktopView?.setEditMode(enabled)
        if (enabled) Toast.makeText(this, "桌面编辑模式：点击应用可改名、修改图标或隐藏。", Toast.LENGTH_SHORT).show()
    }

    private fun openDesktopEntry(uiEntry: DesktopUiEntry) {
        val entry = layoutState?.find(uiEntry.id)
        if (entry == null || !entry.component.enabled) {
            Toast.makeText(this, "应用当前不可用。", Toast.LENGTH_SHORT).show()
            return
        }
        val route = entry.component.route
        if (route != null) {
            openRoute(route)
        } else if (entry.component.source.entryType == OpenHouseComponent.EntryType.FILES) {
            host.launchFiles(this)
        } else if (entry.component.source.entryType == OpenHouseComponent.EntryType.WEBVIEW) {
            openWorkspaceComponent(entry.component.source)
        } else {
            host.launchDynamicComponent(this, entry.component.source)
        }
    }

    private fun openWorkspaceComponent(component: OpenHouseComponent) {
        drawer.closeDrawer(GravityCompat.START)
        if (WorkspaceDestination.normalizeId(component.id) == FIRST_USE_COMPONENT_ID) {
            showFirstUsePage()
            return
        }
        if (WorkspaceDestination.normalizeId(component.id) != DEEPSEEK_API_KEYS_COMPONENT_ID &&
            ::firstUseGuideOverlay.isInitialized
        ) {
            firstUseGuideOverlay.hide()
        }
        if (component.entryType != OpenHouseComponent.EntryType.WEBVIEW) {
            host.launchDynamicComponent(this, component)
            return
        }

        val destination = WorkspaceDestination.Component(component.id)
        val transition = workspaceNavigator.navigate(destination)
        startupStore.recordLast(destination)
        currentRoute = ProductRoute.DESKTOP
        title.text = component.title.ifBlank { component.id }
        doneEditing.visibility = View.GONE
        setWebToolbarMode(true)
        desktopView = null
        pauseWorkspaceContent()
        webPagePool.onPause()
        webMountGate.begin(transition.generation)
        content.removeAllViews()
        content.addView(workspaceLoadingView(component.title), matchFrame())
        updateSetCurrentHomeButton()

        host.resolveComponentWeb(component) { resolution ->
            runOnUiThread {
                if (isFinishing || isDestroyed ||
                    !workspaceNavigator.isCurrent(transition.generation, destination)
                ) return@runOnUiThread
                when (resolution) {
                    is ComponentWebResolution.Resolved -> showResolvedWebComponent(component, resolution.url, transition.generation)
                    is ComponentWebResolution.Unavailable -> showResolvedWebComponent(component, "", transition.generation)
                    ComponentWebResolution.DelegateToHost -> {
                        webMountGate.complete(transition.generation)
                        host.launchDynamicComponent(this, component)
                        showDesktop()
                    }
                }
            }
        }
    }

    private fun showResolvedWebComponent(component: OpenHouseComponent, resolvedUrl: String, generation: Long) {
        val destination = WorkspaceDestination.Component(component.id)
        if (!workspaceNavigator.isCurrent(generation, destination) || !webMountGate.complete(generation)) return
        title.text = component.title.ifBlank { component.id }
        content.removeAllViews()
        val webHost = FrameLayout(this)
        content.addView(webHost, matchFrame())
        webPagePool.show(
            ComponentWebLaunchArgs.from(component, resolvedUrl).copy(
                tabs = pageRegistry.tabsFor(component.id),
            ),
            webHost,
        )
        val selectedTabUrl = pendingComponentTabSelection
            ?.takeIf { it.first == destination.normalizedComponentId }
            ?.let { (_, index) -> pageRegistry.tabsFor(component.id).getOrNull(index)?.url }
        pendingComponentTabSelection
            ?.takeIf { it.first == destination.normalizedComponentId }
            ?.let { (_, index) ->
                webPagePool.selectActiveTab(index)
                pendingComponentTabSelection = null
            }
        if (destination.normalizedComponentId == DEEPSEEK_API_KEYS_COMPONENT_ID &&
            ::firstUseGuideOverlay.isInitialized
        ) {
            firstUseGuideOverlay.show(firstUseGuideOverlay.step())
            if (pendingDeepSeekRechargeChooser) {
                pendingDeepSeekRechargeChooser = false
                mainHandler.post { showDeepSeekRechargeChooser(selectedTabUrl ?: webPagePool.activeAddress) }
            }
        }
        updateWebToolbarActions()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) webPagePool.onResume()
    }

    private fun showFirstUsePage() {
        val destination = WorkspaceDestination.Component(FIRST_USE_COMPONENT_ID)
        workspaceNavigator.navigate(destination)
        currentRoute = ProductRoute.DESKTOP
        startupStore.recordLast(destination)
        title.setText(R.string.oh_first_use)
        doneEditing.visibility = View.GONE
        setWebToolbarMode(false)
        desktopView = null
        pauseWorkspaceContent()
        webPagePool.onPause()
        content.removeAllViews()
        content.addView(
            FirstUsePageView(this),
            matchFrame(),
        )
        if (::firstUseGuideOverlay.isInitialized) firstUseGuideOverlay.show()
        updateSetCurrentHomeButton()
    }

    private fun openDeepSeekApiKeysPage() {
        val componentId = DEEPSEEK_API_KEYS_COMPONENT_ID
        val tabs = pageRegistry.tabsFor(componentId)
        val index = tabs.indexOfFirst { tab ->
            tab.title.contains("API", ignoreCase = true) ||
                tab.url.substringBefore('?').trimEnd('/').endsWith("/api_keys")
        }
        pendingComponentTabSelection = if (index >= 0) componentId to index else null
        openComponentAfterRefresh(componentId)
    }

    private fun openDeepSeekUsagePage() {
        openDeepSeekTab { tab -> tab.title.contains("用量") || tab.title.contains("Usage", true) ||
            tab.url.substringBefore('?').trimEnd('/').endsWith("/usage") }
    }

    private fun openDeepSeekRechargePage() {
        pendingDeepSeekRechargeChooser = true
        openDeepSeekTab { tab -> isDeepSeekTopUpUrl(tab.url) }
    }

    private fun openDeepSeekTab(predicate: (ComponentWebTab) -> Boolean) {
        val componentId = DEEPSEEK_API_KEYS_COMPONENT_ID
        val tabs = pageRegistry.tabsFor(componentId)
        val index = tabs.indexOfFirst(predicate)
        pendingComponentTabSelection = if (index >= 0) componentId to index else null
        openComponentAfterRefresh(componentId)
    }

    private fun showEditDialog(appId: String) {
        val entry = layoutState?.find(appId) ?: return
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val titleInput = EditText(this).apply {
            hint = entry.component.displayTitle()
            setText(entry.override.title)
            maxLines = 1
        }
        val iconInput = EditText(this).apply {
            hint = entry.component.displayIconLabel()
            setText(entry.override.icon.label)
            maxLines = 1
        }
        panel.addView(label("显示名称"))
        panel.addView(titleInput, matchWrap())
        panel.addView(label("图标文字").apply { setPadding(0, dp(12), 0, 0) })
        panel.addView(iconInput, matchWrap())

        val dialog = AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setView(panel)
            .setPositiveButton("保存", null)
            .setNeutralButton("恢复默认", null)
            .setNegativeButton(if (entry.component.fixed) "关闭" else "隐藏", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                layoutState = layoutStore.updateOverride(
                    components,
                    entry.id,
                    titleInput.text?.toString().orEmpty(),
                    DesktopIconOverride(label = iconInput.text?.toString().orEmpty()),
                )
                bindDesktopState()
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                layoutState = layoutStore.resetApp(components, entry.id)
                bindDesktopState()
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                if (!entry.component.fixed) {
                    layoutState = layoutStore.hide(components, entry.id, true)
                    bindDesktopState()
                    if (pageRegistry.isManagedPage(entry.id)) bindWorkspaceSidebar()
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showSettings() {
        webMountGate.cancel()
        workspaceNavigator.navigate(WorkspaceDestination.Route(ProductRoute.SETTINGS))
        currentRoute = ProductRoute.SETTINGS
        title.setText(R.string.oh_settings)
        doneEditing.visibility = View.GONE
        setWebToolbarMode(false)
        desktopView = null
        pauseWorkspaceContent()
        webPagePool.onPause()
        content.removeAllViews()

        val scroll = ScrollView(this)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        scroll.addView(panel, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(heading("默认打开"))
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val selection = startupStore.selection()
        val selected = when (selection) {
            StartupSelection.LastPage -> StartupTarget.LAST_PAGE
            StartupSelection.Desktop -> StartupTarget.DESKTOP
            is StartupSelection.Route -> when (selection.route) {
                ProductRoute.BASIC -> StartupTarget.BASIC
                ProductRoute.ADVANCED -> StartupTarget.ADVANCED
                else -> null
            }
            StartupSelection.Automatic, is StartupSelection.Component -> null
        }
        StartupTarget.values().forEach { target ->
            group.addView(RadioButton(this).apply {
                text = when (target) {
                    StartupTarget.LAST_PAGE -> "上次退出页"
                    StartupTarget.DESKTOP -> "桌面"
                    StartupTarget.BASIC -> "基础模式"
                    StartupTarget.ADVANCED -> "高级 UI"
                }
                tag = target
                isChecked = target == selected
            })
        }
        group.setOnCheckedChangeListener { radioGroup, checkedId ->
            val checked = radioGroup.findViewById<RadioButton>(checkedId)
            (checked?.tag as? StartupTarget)?.let(startupStore::setTarget)
        }
        panel.addView(group, matchWrap())
        when (selection) {
            StartupSelection.Automatic -> panel.addView(body("当前由组件清单选择主页；没有可用主页时打开桌面。"))
            is StartupSelection.Component -> {
                val component = findWorkspaceComponent(WorkspaceDestination.normalizeId(selection.componentId))
                panel.addView(body("当前主页：${component?.title?.ifBlank { component.id } ?: selection.componentId}"))
            }
            else -> Unit
        }

        panel.addView(heading("桌面驻留").apply { setPadding(0, dp(24), 0, 0) })
        val keepResident = Switch(this).apply {
            text = "桌面常驻"
            isChecked = startupStore.keepDesktopResident()
            setOnCheckedChangeListener { _, checked ->
                startupStore.setKeepDesktopResident(checked)
                if (checked) residency.onReturn()
            }
        }
        panel.addView(keepResident, matchWrap())
        panel.addView(body("关闭时，离开桌面 10 分钟后释放桌面 Activity 和显示资源；返回桌面会取消计时。"))

        panel.addView(heading(getString(R.string.oh_manual_settings_title)).apply {
            setPadding(0, dp(24), 0, 0)
        })
        panel.addView(Switch(this).apply {
            text = getString(R.string.oh_manual_hint_toggle)
            isChecked = startupStore.showManualHint()
            setOnCheckedChangeListener { _, checked ->
                startupStore.setShowManualHint(checked)
                updateSetupAttentionVisibility()
            }
        }, matchWrap())
        panel.addView(actionButton(getString(R.string.oh_manual_offline), ::showOfflineManual))

        panel.addView(actionButton("刷新桌面组件") {
            requestDesktopRefresh(force = true) {
                Toast.makeText(this, "桌面组件已刷新。", Toast.LENGTH_SHORT).show()
            }
        })
        panel.addView(actionButton("重置桌面布局") {
            layoutState = layoutStore.reset(components)
            Toast.makeText(this, "桌面布局已重置。", Toast.LENGTH_SHORT).show()
        })

        panel.addView(heading(getString(R.string.oh_web_pages)).apply {
            setPadding(0, dp(24), 0, 0)
        })
        panel.addView(actionButton(getString(R.string.oh_add_web_page), ::showAddCustomPageDialog))
        panel.addView(actionButton(getString(R.string.oh_closed_web_pages), ::showClosedPagesDialog))
        panel.addView(actionButton(getString(R.string.oh_manage_custom_pages), ::showCustomPagesDialog))
        panel.addView(actionButton(getString(R.string.oh_resolver_sources), ::showResolverSourcesDialog))
        panel.addView(actionButton(getString(R.string.oh_refresh_online_pages)) {
            requestDesktopRefresh(force = true) {
                Toast.makeText(this, "在线页面已刷新。", Toast.LENGTH_SHORT).show()
            }
        })
        panel.addView(actionButton(getString(R.string.oh_open_host_settings)) {
            host.launchHostRoute(this, ProductRoute.SETTINGS)
        })
        content.addView(scroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        updateSetCurrentHomeButton()
    }

    private fun showAddCustomPageDialog() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val titleInput = EditText(this).apply { hint = "页面名称"; maxLines = 1 }
        val urlInput = EditText(this).apply { hint = "https://example.com/"; maxLines = 1 }
        val iconInput = EditText(this).apply { hint = "图标名称，可留空"; maxLines = 1 }
        panel.addView(label("名称"))
        panel.addView(titleInput, matchWrap())
        panel.addView(label("地址").apply { setPadding(0, dp(12), 0, 0) })
        panel.addView(urlInput, matchWrap())
        panel.addView(label("图标").apply { setPadding(0, dp(12), 0, 0) })
        panel.addView(iconInput, matchWrap())

        val dialog = AlertDialog.Builder(this)
            .setTitle("添加网页小 App")
            .setView(panel)
            .setPositiveButton("添加", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val page = pageRegistry.addCustomPage(
                    titleInput.text?.toString().orEmpty(),
                    urlInput.text?.toString().orEmpty(),
                    iconInput.text?.toString().orEmpty(),
                )
                if (page == null) {
                    Toast.makeText(this, "请输入名称和有效的 HTTP/HTTPS 地址。", Toast.LENGTH_SHORT).show()
                } else {
                    dialog.dismiss()
                    refreshComponents()
                    showDesktop()
                    Toast.makeText(this, "已添加 ${page.title}。", Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
    }

    private fun showClosedPagesDialog() {
        val hidden = layoutState?.allEntries.orEmpty().filter { entry ->
            entry.hidden && pageRegistry.isManagedPage(entry.id)
        }
        if (hidden.isEmpty()) {
            Toast.makeText(this, "没有已关闭的网页。", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("已关闭的页面")
            .setItems(hidden.map { it.title }.toTypedArray()) { _, index ->
                layoutState = layoutStore.hide(components, hidden[index].id, false)
                bindWorkspaceSidebar()
                Toast.makeText(this, "已恢复 ${hidden[index].title}。", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("全部恢复") { _, _ ->
                layoutState = layoutStore.restoreHidden(components)
                bindWorkspaceSidebar()
                Toast.makeText(this, "已恢复全部页面。", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showCustomPagesDialog() {
        val pages = pageRegistry.customPages()
        if (pages.isEmpty()) {
            Toast.makeText(this, "尚未添加自定义页面。", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("管理自定义页面")
            .setItems(pages.map { "${it.title}\n${it.url}" }.toTypedArray()) { _, index ->
                confirmDeleteCustomPage(pages[index])
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun confirmDeleteCustomPage(page: CustomPage) {
        AlertDialog.Builder(this)
            .setTitle("删除 ${page.title}")
            .setMessage(page.url)
            .setPositiveButton("删除") { _, _ ->
                if (pageRegistry.removeCustomPage(page.id)) {
                    refreshComponents()
                    Toast.makeText(this, "自定义页面已删除。", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showResolverSourcesDialog() {
        val sources = pageRegistry.resolverSources()
        val scroll = ScrollView(this)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        scroll.addView(panel, matchWrap())
        lateinit var dialog: AlertDialog
        sources.forEachIndexed { index, source ->
            panel.addView(resolverSourceView(source, index, sources.size) {
                dialog.dismiss()
                showResolverSourcesDialog()
            })
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("网页地址来源")
            .setView(scroll)
            .setPositiveButton("新增") { _, _ -> showAddResolverSourceDialog() }
            .setNeutralButton("恢复默认") { _, _ ->
                pageRegistry.resetResolverSources()
                requestDesktopRefresh(force = true)
            }
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()
    }

    private fun resolverSourceView(
        source: ResolverSource,
        index: Int,
        count: Int,
        refreshDialog: () -> Unit,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(6), 0, dp(10))
        addView(Switch(this@OpenHouseActivity).apply {
            text = source.url
            isChecked = source.enabled
            setOnCheckedChangeListener { _, enabled ->
                pageRegistry.setResolverSourceEnabled(source.url, enabled)
            }
        }, matchWrap())
        addView(LinearLayout(this@OpenHouseActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(sourceActionButton("上移", index > 0) {
                pageRegistry.moveResolverSource(source.url, -1)
                refreshDialog()
            })
            addView(sourceActionButton("下移", index < count - 1) {
                pageRegistry.moveResolverSource(source.url, 1)
                refreshDialog()
            })
            addView(sourceActionButton("测试", true) {
                pageRegistry.testSourceAsync(source.url) { success, message ->
                    runOnUiThread {
                        Toast.makeText(
                            this@OpenHouseActivity,
                            if (success) "解析成功：$message" else message,
                            if (success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            })
            if (!source.builtIn) {
                addView(sourceActionButton("删除", true) {
                    pageRegistry.removeResolverSource(source.url)
                    refreshDialog()
                })
            }
        }, matchWrap())
    }

    private fun sourceActionButton(text: String, enabled: Boolean, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        isEnabled = enabled
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(4) }
    }

    private fun showAddResolverSourceDialog() {
        val input = EditText(this).apply {
            hint = "https://example.com/openhouse-links.json"
            maxLines = 2
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("新增解析地址")
            .setView(input)
            .setPositiveButton("添加", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (pageRegistry.addResolverSource(input.text?.toString().orEmpty())) {
                    dialog.dismiss()
                    requestDesktopRefresh(force = true)
                    Toast.makeText(this, "解析地址已添加。", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "请输入未添加过的 HTTPS JSON 地址。", Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
    }

    private fun showAbout() {
        webMountGate.cancel()
        workspaceNavigator.navigate(WorkspaceDestination.Route(ProductRoute.ABOUT))
        currentRoute = ProductRoute.ABOUT
        title.setText(R.string.oh_about)
        doneEditing.visibility = View.GONE
        setWebToolbarMode(false)
        desktopView = null
        pauseWorkspaceContent()
        webPagePool.onPause()
        content.removeAllViews()

        val scroll = ScrollView(this)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        scroll.addView(panel, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(heading(getString(R.string.oh_about_product_name)))
        panel.addView(body(getString(R.string.oh_about_description)))
        panel.addView(body(getString(R.string.oh_about_edition, editionName(host.edition()))))
        panel.addView(body(getString(R.string.oh_about_environment, editionEnvironment(host.edition()))))
        panel.addView(body(getString(R.string.oh_about_version, appVersion())))

        panel.addView(heading(getString(R.string.oh_about_apk_repository)).apply {
            setPadding(0, dp(24), 0, 0)
        })
        panel.addView(linkButton("OpenHouse APK", APK_REPOSITORY_URL))

        panel.addView(heading(getString(R.string.oh_about_repositories)).apply {
            setPadding(0, dp(24), 0, 0)
        })
        productRepositories().forEach { (name, url) -> panel.addView(linkButton(name, url)) }

        panel.addView(heading(getString(R.string.oh_about_acknowledgements)).apply {
            setPadding(0, dp(24), 0, 0)
        })
        acknowledgementRepositories().forEach { (name, url) -> panel.addView(linkButton(name, url)) }

        content.addView(scroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        updateSetCurrentHomeButton()
    }

    @Suppress("DEPRECATION")
    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }.getOrDefault("").ifBlank { getString(R.string.oh_about_version_unknown) }

    private fun editionLabel(edition: HostEdition): Int = when (edition) {
        HostEdition.TERMUX_EMBEDDED -> R.string.oh_edition_all_in_one
        HostEdition.NATIVE_ANDROID -> R.string.oh_edition_native
    }

    private fun editionName(edition: HostEdition): String = getString(
        when (edition) {
            HostEdition.TERMUX_EMBEDDED -> R.string.oh_about_edition_all_in_one
            HostEdition.NATIVE_ANDROID -> R.string.oh_about_edition_native
        },
    )

    private fun editionEnvironment(edition: HostEdition): String = getString(
        when (edition) {
            HostEdition.TERMUX_EMBEDDED -> R.string.oh_about_environment_embedded
            HostEdition.NATIVE_ANDROID -> R.string.oh_about_environment_external
        },
    )

    private fun productRepositories(): List<Pair<String, String>> = listOf(
        "WuxianPi Runtime" to "https://github.com/jiwuyou/wuxianpi",
        "service-manager" to "https://github.com/jiwuyou/service-manager",
        "WuxianPi Rescue" to "https://github.com/jiwuyou/wuxianpi-rescue",
        "OpenHouse Docs" to "https://github.com/jiwuyou/openhouse-docs",
    )

    private fun acknowledgementRepositories(): List<Pair<String, String>> = listOf(
        "Operit" to "https://github.com/AAswordman/Operit",
        "Termux" to "https://github.com/termux/termux-app",
        "Pi" to "https://github.com/earendil-works/pi",
        "OpenAI Codex" to "https://github.com/openai/codex",
    )

    private fun linkButton(name: String, url: String) = Button(this).apply {
        text = "$name\n$url"
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTextColor(ContextCompat.getColor(this@OpenHouseActivity, R.color.oh_text))
        textSize = 13f
        minHeight = dp(58)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setBackgroundResource(R.drawable.oh_button_background)
        setOnClickListener { openExternalUrl(url) }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        }
    }

    private fun openExternalUrl(url: String) {
        openExternalUri(Uri.parse(url))
    }

    private fun openExternalUri(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: RuntimeException) {
            Toast.makeText(this, R.string.oh_about_open_link_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setWebToolbarMode(enabled: Boolean) {
        if (!::webToolbarController.isInitialized) return
        webToolbarMode = enabled
        if (!enabled && ::pageRefreshDrawer.isInitialized) pageRefreshDrawer.close()
        if (::pageRefreshDrawer.isInitialized) pageRefreshDrawer.setAvailable(enabled)
        titleGroup.visibility = if (enabled) View.GONE else View.VISIBLE
        updateSetupAttentionVisibility()
        openBrowser.visibility = if (enabled) View.VISIBLE else View.GONE
        pageActions.visibility = if (enabled && returnToSmallAppUrl.isNullOrBlank()) View.VISIBLE else View.GONE
        returnSmallApp.visibility = if (enabled && !returnToSmallAppUrl.isNullOrBlank()) View.VISIBLE else View.GONE
        closeWebPage.visibility = View.GONE
        collapseWebToolbar.visibility = if (enabled) View.VISIBLE else View.GONE
        controlWeb.visibility = if (enabled) View.VISIBLE else View.GONE
        webToolbarController.setWebMode(enabled)
        updateWebToolbarActions()
    }

    private fun updateWebToolbarActions() {
        if (!::webPagePool.isInitialized || !::openBrowser.isInitialized) return
        val args = webPagePool.activeArgs
        val address = webPagePool.activeAddress
        openBrowser.isEnabled = address.isNotBlank() || floatingWindowStore.load() != null
        openBrowser.alpha = if (openBrowser.isEnabled) 1f else 0.45f
        val returningToSmallApp = !returnToSmallAppUrl.isNullOrBlank()
        pageActions.isEnabled = args != null && !returningToSmallApp
        returnSmallApp.isEnabled = returningToSmallApp
        pageActions.visibility = if (webToolbarMode && !returningToSmallApp) View.VISIBLE else View.GONE
        returnSmallApp.visibility = if (webToolbarMode && returningToSmallApp) View.VISIBLE else View.GONE
        pageRefreshDrawer.updateEnabledState()
        closeWebPage.visibility = if (webToolbarMode && pageRegistry.isManagedPage(args?.componentId)) {
            View.VISIBLE
        } else {
            View.GONE
        }
        controlWeb.isEnabled = args?.hasControlEntry == true
        controlWeb.alpha = if (controlWeb.isEnabled) 1f else 0.45f
    }

    private fun openActiveWebInBrowser() {
        val address = webPagePool.activeAddress
        if (address.isBlank()) {
            Toast.makeText(this, R.string.oh_component_web_no_address, Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) }
            .onFailure {
                copyAddress(webPagePool.activeArgs?.title.orEmpty().ifBlank { "URL" }, address)
                Toast.makeText(this, R.string.oh_browser_open_failed_copied, Toast.LENGTH_LONG).show()
            }
    }

    private fun refreshOrReturnToSmallApp() {
        val returnUrl = returnToSmallAppUrl
        if (!returnUrl.isNullOrBlank()) {
            webPagePool.loadActiveUrl(returnUrl)
            returnToSmallAppUrl = null
            updateWebToolbarActions()
        } else {
            webPagePool.reloadActive()
        }
    }

    private fun showWebPresentationMenu() {
        val address = webPagePool.activeAddress
        val last = floatingWindowStore.load()
        val entries = buildList {
            add(WebPresentationMenu.Entry(getString(R.string.oh_current_page)) {
                floatingWebViewHost.close()
                returnToSmallAppUrl = null
                updateWebToolbarActions()
            })
            if (address.isNotBlank()) {
                add(WebPresentationMenu.Entry(getString(R.string.oh_open_floating)) {
                    webPagePool.activeArgs?.let { args ->
                        val returnUrl = webPagePool.previousAddress.ifBlank { args.loadUrl }
                        val snapshot = FloatingWindowSnapshot(
                            title = args.title,
                            conversationUrl = address,
                            returnUrl = returnUrl,
                            x = 0,
                            y = 0,
                            width = dp(340),
                            height = dp(460),
                            updatedAt = System.currentTimeMillis(),
                        )
                        floatingWebViewHost.open(snapshot)
                        returnToSmallAppUrl = returnUrl
                        updateWebToolbarActions()
                    }
                })
            }
            if (last != null) {
                add(WebPresentationMenu.Entry(getString(R.string.oh_open_last_floating)) {
                    floatingWebViewHost.open(last)
                    returnToSmallAppUrl = last.returnUrl.ifBlank { null }
                    updateWebToolbarActions()
                })
            }
            if (address.isNotBlank()) {
                add(WebPresentationMenu.Entry(getString(R.string.oh_open_in_browser)) {
                    openActiveWebInBrowser()
                })
            }
        }
        WebPresentationMenu(this).show(openBrowser, entries)
    }

    private fun closeCurrentWebPage() {
        val id = webPagePool.activeArgs?.componentId.orEmpty()
        if (!pageRegistry.isManagedPage(id)) return
        layoutState = layoutStore.hide(components, id, true)
        bindWorkspaceSidebar()
        showDesktop()
    }

    private fun copyAddress(label: String, address: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, address))
    }

    private fun workspaceWebCallbacks() = object : EmbeddedWebPagePool.Callbacks {
        override fun onStateChanged(args: ComponentWebLaunchArgs, state: ComponentWebPageState) {
            if (workspaceNavigator.current == WorkspaceDestination.Component(args.componentId)) updateWebToolbarActions()
        }

        override fun onOpenControl(args: ComponentWebLaunchArgs) {
            host.launchComponentControl(this@OpenHouseActivity, args)
        }

        override fun onOpenMaintenance() {
            host.launchMaintenance(this@OpenHouseActivity)
        }

        override fun onOpenExternal(uri: Uri) {
            openExternalUri(uri)
        }

        override fun onCopyAddress(args: ComponentWebLaunchArgs, address: String) {
            if (address.isBlank()) {
                Toast.makeText(this@OpenHouseActivity, R.string.oh_component_web_no_address, Toast.LENGTH_SHORT).show()
                return
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            clipboard.setPrimaryClip(ClipData.newPlainText(args.title, address))
            Toast.makeText(this@OpenHouseActivity, R.string.oh_address_copied, Toast.LENGTH_SHORT).show()
        }

        override fun onTabSelected(args: ComponentWebLaunchArgs, tab: ComponentWebTab): Boolean {
            if (WorkspaceDestination.normalizeId(args.componentId) != DEEPSEEK_API_KEYS_COMPONENT_ID) {
                return false
            }
            if (isDeepSeekTopUpUrl(tab.url)) {
                showDeepSeekRechargeChooser(tab.url)
                return true
            }
            webPagePool.setActiveUserAgent(MOBILE_PAYMENT_USER_AGENT)
            return false
        }

        override fun shouldOpenInside(args: ComponentWebLaunchArgs, uri: Uri): Boolean =
            pageRegistry.canOpenInside(args.componentId, uri)
    }

    private fun attachWorkspaceContent(workspaceContent: WorkspaceContent) {
        if (activeWorkspaceContent !== workspaceContent) activeWorkspaceContent?.onPause()
        activeWorkspaceContent = workspaceContent
        (workspaceContent.view.parent as? ViewGroup)?.removeView(workspaceContent.view)
        content.removeAllViews()
        content.addView(workspaceContent.view, matchFrame())
        if (hasWindowFocus()) workspaceContent.onResume()
    }

    private fun pauseWorkspaceContent() {
        activeWorkspaceContent?.onPause()
        activeWorkspaceContent = null
    }

    private fun isDeepSeekTopUpUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals("platform.deepseek.com", ignoreCase = true) &&
            uri.path.orEmpty().trimEnd('/') == "/top_up"
    }

    private fun showDeepSeekRechargeChooser(url: String) {
        lateinit var chooser: AlertDialog
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        panel.addView(body("两个选项都会打开同一个 DeepSeek 充值页面。"))
        panel.addView(actionButton("支付宝充值（推荐）") {
            chooser.dismiss()
            showDeepSeekPaymentPage(url, desktop = false)
        })
        panel.addView(body("使用手机页面，可尝试直接跳转支付宝。"))
        panel.addView(actionButton("微信充值") {
            chooser.dismiss()
            showDeepSeekPaymentPage(url, desktop = true)
        })
        panel.addView(body("使用桌面版页面。点击“去支付”后截屏二维码，再使用微信扫一扫从相册识别。"))
        chooser = AlertDialog.Builder(this)
            .setTitle("选择充值方式")
            .setView(panel)
            .setNegativeButton("取消", null)
            .create()
        chooser.show()
    }

    private fun showDeepSeekPaymentPage(url: String, desktop: Boolean) {
        webPagePool.loadActiveUrlWithUserAgent(
            address = url,
            userAgent = if (desktop) DESKTOP_PAYMENT_USER_AGENT else MOBILE_PAYMENT_USER_AGENT,
        )
    }

    private fun trimRetainedContents(keep: Int) {
        while (retainedContents.size > keep.coerceAtLeast(1)) {
            val oldest = retainedContents.entries.firstOrNull { it.value !== activeWorkspaceContent } ?: return
            retainedContents.remove(oldest.key)
            (oldest.value.view.parent as? ViewGroup)?.removeView(oldest.value.view)
            oldest.value.destroy()
        }
    }

    private fun workspaceLoadingView(componentTitle: String): View = TextView(this).apply {
        text = getString(R.string.oh_workspace_connecting, componentTitle.ifBlank { getString(R.string.oh_app_name) })
        gravity = Gravity.CENTER
        setTextColor(ContextCompat.getColor(this@OpenHouseActivity, R.color.oh_text_secondary))
        textSize = 15f
    }

    private fun routeTitle(route: ProductRoute): String = when (route) {
        ProductRoute.BASIC -> getString(R.string.oh_basic)
        ProductRoute.ADVANCED -> getString(R.string.oh_advanced)
        ProductRoute.REPAIR -> getString(R.string.oh_repair)
        ProductRoute.SETTINGS -> getString(R.string.oh_settings)
        ProductRoute.ABOUT -> getString(R.string.oh_about)
        else -> getString(R.string.oh_app_name)
    }

    private fun releaseDesktopAndFinish() {
        if (released || isFinishing) return
        released = true
        releaseDesktopResources()
        host.onDesktopReleased()
        finish()
    }

    private fun releaseDesktopResources() {
        desktopView?.releaseResources()
        desktopView = null
        layoutState = null
        components = emptyList()
        registryComponents = emptyList()
        activeWorkspaceContent?.onPause()
        activeWorkspaceContent = null
        retainedContents.values.forEach { workspaceContent ->
            (workspaceContent.view.parent as? ViewGroup)?.removeView(workspaceContent.view)
            workspaceContent.destroy()
        }
        retainedContents.clear()
        if (::webPagePool.isInitialized) webPagePool.destroy()
        if (::content.isInitialized) content.removeAllViews()
    }

    private fun parseRoute(value: String?): ProductRoute? = try {
        value?.trim()?.uppercase()?.let(ProductRoute::valueOf)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun heading(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@OpenHouseActivity, R.color.oh_text))
        textSize = 18f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@OpenHouseActivity, R.color.oh_text_secondary))
        textSize = 13f
    }

    private fun body(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@OpenHouseActivity, R.color.oh_text_secondary))
        textSize = 14f
        setPadding(0, dp(8), 0, 0)
    }

    private fun actionButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setBackgroundResource(R.drawable.oh_button_background)
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)).apply {
            topMargin = dp(10)
        }
    }

    private fun matchWrap() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    private fun matchFrame() = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val APK_REPOSITORY_URL = "https://github.com/jiwuyou/openhouseai-app"
        const val MANUAL_PAGE_ID = "openhouse.guide"
        const val OFFLINE_MANUAL_URL = "file:///android_asset/openhouse/guide/index.html"
        const val REGISTRY_REFRESH_DEBOUNCE_MS = 750L
        const val SERVICE_STATE_POLL_MS = 900L
        const val RESCUE_SHUTDOWN_RECHECK_MS = 1_500L
        const val FIRST_USE_COMPONENT_ID = "openhouse.first-use"
        const val DEEPSEEK_API_KEYS_COMPONENT_ID = "openhouse.api-keys"
        const val DESKTOP_PAYMENT_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MOBILE_PAYMENT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        const val MAX_RETAINED_NATIVE_CONTENTS = 2
    }
}

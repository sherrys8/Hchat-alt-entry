package h.Hchat;

import android.app.Application;
import android.content.Context;
import android.os.Process;

import h.Hchat.dexkit.DexFinder;
import h.Hchat.hooks.api.media.WeChatImageApi;
import h.Hchat.hooks.core.FeatureRegistry;
import h.Hchat.hooks.core.FeatureContext;
import h.Hchat.hooks.core.DexInstallScheduler;
import h.Hchat.hooks.core.FeatureManager;
import h.Hchat.hooks.core.HookRegistry;
import h.Hchat.hooks.items.conversationtabs.ConversationTabsFeature;
import h.Hchat.hooks.items.custombottombar.CustomBottomBarFeature;
import h.Hchat.hooks.items.script.ScriptPluginRuntime;
import h.Hchat.hooks.items.script.agent.CodexWebGuard;
import h.Hchat.hooks.items.script.agent.ModuleResourceMenuFallback;
import h.Hchat.hooks.items.script.agent.ScriptPluginAgentLocalReverseTools;
import h.Hchat.loader.utils.NativeLibraryLoader;
import h.Hchat.preferences.ConfigStore;
import h.Hchat.preferences.HchatStorage;
import h.Hchat.dexkit.DexBridgeHolder;
import h.Hchat.event.EventBus;
import h.Hchat.ui.UIRegistry;
import h.Hchat.utils.HLog;
import h.Hchat.utils.KavaReflector;

import org.luckypray.dexkit.DexKitBridge;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedModule;

/**
 * 模块入口。
 *
 * 精简版启动流程：
 * 1. onPackageReady → 过滤目标包 + 目标进程
 * 2. 小程序子进程只安装显式声明的小程序脚本插件
 * 3. 主进程在 Tinker attach 后优先安装自定义底栏 Hook
 * 4. Application.onCreate 后异步初始化完整模块
 *
 * 进程过滤：主进程加载完整精简模块；:appbrand* 使用独立的脚本插件运行时。
 */
public class ModuleEntry extends XposedModule {
    private static final String TAG = "[Hchat:Entry]";
    private static final String WECHAT_PKG = "com.tencent.mm";
    private static final Object DEXKIT_CREATE_LOCK = new Object();
    private static final Map<String, DexKitBridge> DEXKIT_BRIDGES = new ConcurrentHashMap<>();

    // 全局基础设施实例（模块生命周期内单例）
    private final EventBus eventBus = EventBus.get();
    private final UIRegistry uiRegistry = UIRegistry.get();

    private String processName;
    private volatile String reloadApkPath;
    private volatile ClassLoader reloadClassLoader;
    private volatile Application reloadApplication;
    private volatile FeatureManager featureManager;
    private volatile FeatureContext featureContext;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        bindModule(param);
    }

    private void bindModule(ModuleLoadedParam param) {
        processName = param.getProcessName();
        HLog.bind(this);
        NativeLibraryLoader.bindModuleApk(getModuleApplicationInfo().sourceDir);
        HookRegistry.get().bind(this);
    }

    private boolean prepareHotReload() {
        if (!HchatStorage.INSTANCE.enableHotReload()) {
            HLog.e(TAG + " 配置存储不能独立释放，已禁用热重载: " + processName);
            return false;
        }
        HookRegistry.get().enableHotReload();
        return true;
    }

    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        Application app = reloadApplication;
        if (app == null) {
            if (processName != null && (processName.equals(WECHAT_PKG) || processName.contains(":appbrand"))) {
                HLog.i(TAG + " 当前进程尚未初始化完成，请稍后重试或重启: " + processName);
            }
            return false;
        }
        boolean main = app.getPackageName().equals(processName);
        try {
            String reason = HookRegistry.get().retireForHotReload(() -> {
                if (main) {
                    FeatureManager manager = featureManager;
                    FeatureContext context = featureContext;
                    featureManager = null;
                    featureContext = null;
                    if (manager != null && context != null) {
                        manager.destroyForHotReload(context);
                    }
                    closeDexKitBridges();
                    eventBus.clearAll();
                    uiRegistry.clear();
                }
                String apkPath = reloadApkPath != null ? reloadApkPath : app.getApplicationInfo().sourceDir;
                try {
                    param.setSavedInstanceState(new Object[]{
                            app,
                            apkPath,
                            reloadClassLoader != null ? reloadClassLoader : app.getClassLoader()
                    });
                } catch (IllegalArgumentException unsupported) {
                    param.setSavedInstanceState(app);
                }
                return HchatStorage.INSTANCE.closeForHotReload();
            }, true);
            if (reason == null) return true;
            HLog.e(TAG + " 拒绝热重载: " + processName + "，" + reason);
        } catch (Throwable error) {
            HLog.e(TAG + " 热重载准备失败: " + processName, error);
        }
        return false;
    }

    @Override
    public void onHotReloaded(HotReloadedParam param) {
        boolean restored;
        try {
            restored = HookRegistry.get().restoreHooks(param.getOldHookHandles(), () -> {
                bindModule(param);
                if (!prepareHotReload()) throw new IllegalStateException("热重载存储初始化失败: " + processName);
            }, () -> restoreProcess(param));
        } catch (RuntimeException | Error error) {
            HLog.e(TAG + " 热重载接管失败: " + processName, error);
            throw error;
        }
        if (restored) {
            HLog.i(TAG + " 热重载完成: " + processName);
        } else {
            HLog.e(TAG + " 热重载后部分功能未恢复，请重启进程: " + processName);
        }
    }

    private boolean restoreProcess(HotReloadedParam param) {
        Object state = param.getSavedInstanceState();
        String savedApkPath = null;
        ClassLoader savedClassLoader = null;
        // 旧版数组可能附带诊断信息，按类型提取可复用的宿主数据。
        if (state instanceof Object[] parts && (parts.length == 3 || parts.length == 5)) {
            state = parts[0];
            savedApkPath = parts[1] instanceof String path ? path : null;
            savedClassLoader = parts[2] instanceof ClassLoader loader ? loader : null;
        }
        if (!(state instanceof Application app)
                || !isWeChatPackage(app.getPackageName())
                || !(app.getPackageName().equals(processName) || isAppBrandProcess(app.getPackageName()))
                || !Process.is64Bit() || app.getClassLoader() == null) {
            throw new IllegalStateException("热重载缺少有效的宿主，请重启进程: " + processName);
        }
        boolean main = app.getPackageName().equals(processName);
        ClassLoader hostClassLoader = savedClassLoader != null ? savedClassLoader : app.getClassLoader();
        String apkPath = savedApkPath != null ? savedApkPath : app.getApplicationInfo().sourceDir;
        reloadApkPath = apkPath;
        reloadClassLoader = hostClassLoader;
        if (!main) {
            return initializeAppBrandProcess(app, hostClassLoader);
        }
        try {
            ConversationTabsFeature.installEarly(hostClassLoader);
        } catch (Throwable e) {
            HLog.e(TAG + " 标签分组热重载安装失败", e);
        }
        installCustomBottomBarEarly(app, hostClassLoader);
        boolean ok = initModuleSync(app, apkPath, hostClassLoader, null);
        reloadApplication = app;
        return ok;
    }

    @Override
    public void onPackageReady(PackageReadyParam ready) {
        if (!ready.isFirstPackage()) return;
        if (!isWeChatPackage(ready.getPackageName())) {
            detach();
            return;
        }
        if (!Process.is64Bit()) {
            HLog.e(TAG + " 当前版本仅支持 ARM64 微信进程，跳过32位进程: " + processName);
            detach();
            return;
        }

        boolean main = isMainProcess(ready);
        boolean appBrand = isAppBrandProcess(ready.getPackageName());
        reloadApkPath = ready.getApplicationInfo().sourceDir;
        if (main || appBrand) prepareHotReload();

        if (!main) {
            if (appBrand) {
                installAppBrandProcessHook(ready);
            }
            return;
        }

        installMarsCdnHook(ready);
        installCustomBottomBarEarlyHook(ready);

        HookRegistry.get().intercept(
                KavaReflector.findDeclaredMethod(Application.class, "onCreate"),
                "entry.main.app_create",
                chain -> {
                    Application app = (Application) chain.getThisObject();
                    boolean target = app != null && ready.getPackageName().equals(app.getPackageName());
                    Object result = chain.proceed();
                    if (!target) return result;
                    ClassLoader hostClassLoader = resolveHostClassLoader(app, ready);
                    reloadClassLoader = hostClassLoader;
                    try {
                        ConversationTabsFeature.installEarly(hostClassLoader);
                    } catch (Throwable e) {
                        HLog.e(TAG + " 标签分组早期安装失败", e);
                    }
                    installCustomBottomBarEarly(app, hostClassLoader);
                    String apkPath = ready.getApplicationInfo().sourceDir;
                    new Thread(() -> {
                        initModuleSync(app, apkPath, hostClassLoader, ready);
                        reloadApplication = app;
                    }, "Hchat-Init").start();
                    return result;
                }
        );
    }

    // ============ 包名与进程判断 ============

    /**
     * 判断是否为目标微信包。
     * 支持 com.tencent.mm 以及以 com.tencent.mm 开头的分身包名。
     */
    private boolean isWeChatPackage(String packageName) {
        return packageName != null && packageName.startsWith(WECHAT_PKG);
    }

    /**
     * 判断是否为主进程。
     * 微信主进程的 processName 等于 packageName。
     */
    private boolean isMainProcess(PackageReadyParam ready) {
        String process = processName;
        return process == null || process.equals(ready.getPackageName());
    }

    private boolean isAppBrandProcess(String packageName) {
        String process = processName;
        return process != null && packageName != null && process.startsWith(packageName + ":appbrand");
    }

    private Method tinkerAttachMethod(PackageReadyParam ready) {
        Class<?> owner = KavaReflector.loadClass(
                "com.tencent.tinker.loader.app.TinkerApplication", ready.getClassLoader());
        return KavaReflector.findDeclaredMethod(owner, "onBaseContextAttached",
                Context.class, long.class, long.class);
    }

    private void installAppBrandProcessHook(PackageReadyParam ready) {
        try {
            HookRegistry.get().intercept(
                    tinkerAttachMethod(ready),
                    "entry.appbrand.tinker_attach",
                    chain -> {
                        Object result = chain.proceed();
                        Context context = (Context) chain.getArg(0);
                        ClassLoader loader = resolveTinkerClassLoader(chain.getThisObject());
                        if (loader == null) {
                            loader = resolveHostClassLoader(context, ready);
                        }
                        installAppBrandProcessHook(context, loader, false);
                        return result;
                    }
            );
        } catch (Throwable e) {
            HLog.e(TAG + " 小程序进程早期入口安装失败: " + e.getMessage(), e);
        }
        try {
            HookRegistry.get().intercept(
                    KavaReflector.findDeclaredMethod(Application.class, "onCreate"),
                    "entry.appbrand.app_create",
                    chain -> {
                        Object result = chain.proceed();
                        Application app = (Application) chain.getThisObject();
                        if (app != null && ready.getPackageName().equals(app.getPackageName())) {
                            initializeAppBrandProcess(app, resolveHostClassLoader(app, ready));
                        }
                        return result;
                    }
            );
        } catch (Throwable e) {
            HLog.e(TAG + " 小程序进程兜底入口安装失败: " + e.getMessage(), e);
        }
    }

    private boolean initializeAppBrandProcess(Application app, ClassLoader loader) {
        boolean restored = installAppBrandProcessHook(app, loader, true);
        reloadClassLoader = loader;
        reloadApplication = app;
        return restored;
    }

    private boolean installAppBrandProcessHook(Context context,
                                              ClassLoader classLoader,
                                              boolean applicationReady) {
        if (applicationReady) {
            ScriptPluginRuntime.installAppBrandProcess(
                    context,
                    classLoader,
                    processName
            );
        }
        return true;
    }

    // ============ 模块初始化 ============

    private void installMarsCdnHook(PackageReadyParam ready) {
        WeChatImageApi.installMarsCdnManagerHook(
                ready.getClassLoader(), message -> HLog.e("[Hchat:WechatApi] " + message));
    }

    private void installCustomBottomBarEarlyHook(PackageReadyParam ready) {
        try {
            HookRegistry.get().intercept(
                    tinkerAttachMethod(ready),
                    "entry.custom_bottom_bar.tinker_attach",
                    chain -> {
                        Object result = chain.proceed();
                        Context context = (Context) chain.getArg(0);
                        ClassLoader classLoader = resolveTinkerClassLoader(chain.getThisObject());
                        if (classLoader == null) {
                            classLoader = resolveHostClassLoader(context, ready);
                        }
                        installCustomBottomBarEarly(context, classLoader);
                        return result;
                    }
            );
        } catch (Throwable e) {
            HLog.e(TAG + " 自定义底栏早期入口安装失败: " + e.getMessage(), e);
        }
    }

    private void installCustomBottomBarEarly(Context context, ClassLoader classLoader) {
        try {
            CustomBottomBarFeature.installEarly(context, classLoader);
        } catch (Throwable e) {
            HLog.e(TAG + " 自定义底栏早期Hook失败: " + e.getMessage(), e);
        }
    }

    private ClassLoader resolveTinkerClassLoader(Object tinkerApplication) {
        try {
            Object value = KavaReflector.invokeMethod(tinkerApplication, "getClassLoader");
            return value instanceof ClassLoader ? (ClassLoader) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean initModuleSync(Context hostContext,
                                   String apkPath,
                                   ClassLoader hostClassLoader,
                                   PackageReadyParam ready) {
        try {
            // 1. 加载 Native 库（DexKit）
            NativeLibraryLoader nativeLibraryLoader = new NativeLibraryLoader();
            nativeLibraryLoader.loadDexKit(hostContext, getClass().getClassLoader());
            nativeLibraryLoader.loadSilkCodec(hostContext, getClass().getClassLoader());

            // 2. 创建模块自身 Context，并把旧版 FastKV 配置迁移到 MMKV
            Context moduleContext = createModuleContext(hostContext);
            HchatStorage.migrateLegacyFastKv(hostContext);
            ConfigStore configStore = new ConfigStore(hostContext);

            ModuleResourceMenuFallback.INSTANCE.install(hostClassLoader);

            DexInstallScheduler.runDexKitTask(() -> {
                // 3. 初始化 DexKit。优先使用 Tinker 之后的运行时 ClassLoader。
                DexKitBridge dexKit = createDexKitBridge(hostClassLoader, apkPath);
                DexFinder finder = new DexFinder(dexKit, hostClassLoader, hostContext);
                WeChatImageApi.installMarsCdnManagerHook(
                        finder.marsCdnManagerClass,
                        message -> HLog.e("[Hchat:WechatApi] " + message));

                // 4. 创建共享 DexKit 服务
                DexBridgeHolder dexBridgeHolder = new DexBridgeHolder(
                        dexKit, finder, hostClassLoader, apkPath);
                ScriptPluginAgentLocalReverseTools.install(dexBridgeHolder, hostContext);

                // 5. 创建统一上下文
                featureContext = new FeatureContext(
                        hostContext,
                        moduleContext != null ? moduleContext : hostContext,
                        hostClassLoader,
                        ready,
                        dexKit,
                        finder,
                        eventBus,
                        configStore,
                        dexBridgeHolder,
                        uiRegistry
                );

                // 6. 注册并安装所有功能模块
                featureManager = FeatureRegistry.createDefaultManager();
                featureManager.installAll(featureContext);

                // codex 网页版保活：微信进程重启后把上次开着的服务自动拉回来
                CodexWebGuard.INSTANCE.restore(hostContext);

                // 7. 防崩兜底：微信 8.0.76 消息描述文本方法对 null 调 isEmpty() 崩溃（收到特殊小程序电商卡片消息触发）
                installMsgDescTextFallback(finder);
            });
            return true;
        } catch (Throwable e) {
            HLog.e(TAG + " 初始化失败: " + e, e);
            return false;
        }
    }

    /**
     * 防崩兜底：微信 8.0.76 的 pt0.r.l(Context, boolean) 存在未初始化局部变量，
     * 收到特殊小程序电商卡片消息（type 44 + ecsInfo）时 String.isEmpty() 对 null 调用导致崩溃。
     * 仅在消息描述调用抛出空指针异常时兜底返回空串。
     */
    private void installMsgDescTextFallback(DexFinder finder) {
        try {
            finder.resolveMsgDescTextApi();
            if (finder.msgDescTextMethods.isEmpty()) {
                HLog.e("[Hchat:WechatApi] 消息描述防崩兜底未定位到方法");
                return;
            }
            for (Method method : finder.msgDescTextMethods) {
                if (method == null) continue;
                try {
                    HookRegistry.get().intercept(
                            method,
                            "entry.msg_desc_fallback." + method.getDeclaringClass().getSimpleName() + "." + method.getName(),
                            chain -> {
                                try {
                                    return chain.proceed();
                                } catch (NullPointerException ignored) {
                                    return "";
                                }
                            }
                    );
                } catch (Throwable e) {
                    HLog.e("[Hchat:WechatApi] 消息描述防崩兜底安装失败: " + method, e);
                }
            }
        } catch (Throwable e) {
            HLog.e(TAG + " 消息描述防崩兜底安装失败: " + e.getMessage(), e);
        }
    }

    /**
     * 创建模块自身的 Context。
     * 通过 createPackageContext 获取模块自身的 Context，
     * 以便访问模块资源。
     */
    private Context createModuleContext(Context hostContext) {
        try {
            return hostContext.createPackageContext(
                    "h.Hchat",
                    Context.CONTEXT_IGNORE_SECURITY | Context.CONTEXT_INCLUDE_CODE
            );
        } catch (Throwable e) {
            return null;
        }
    }

    private ClassLoader resolveHostClassLoader(Context hostContext,
                                               PackageReadyParam ready) {
        ClassLoader lpClassLoader = ready.getClassLoader();
        ClassLoader contextClassLoader = null;
        ClassLoader threadClassLoader = null;
        try {
            contextClassLoader = hostContext.getClassLoader();
        } catch (Throwable ignored) {}
        try {
            threadClassLoader = Thread.currentThread().getContextClassLoader();
        } catch (Throwable ignored) {}

        if (isTinkerClassLoader(contextClassLoader)) return contextClassLoader;
        if (isTinkerClassLoader(threadClassLoader)) return threadClassLoader;
        if (contextClassLoader != null) return contextClassLoader;
        if (threadClassLoader != null) return threadClassLoader;
        return lpClassLoader;
    }

    private DexKitBridge createDexKitBridge(ClassLoader classLoader, String apkPath) {
        synchronized (DEXKIT_CREATE_LOCK) {
            String key = apkPath != null ? apkPath : "";
            DexKitBridge cached = DEXKIT_BRIDGES.get(key);
            if (cached != null) return cached;
            // 仅缓存轻量入口；实际查询才加载，连续空闲 30 秒后释放 native 分析资源。
            DexKitBridge bridge = DexKitBridge.createManaged(apkPath, 30_000L);
            DEXKIT_BRIDGES.put(key, bridge);
            return bridge;
        }
    }

    private void closeDexKitBridges() {
        synchronized (DEXKIT_CREATE_LOCK) {
            for (DexKitBridge bridge : DEXKIT_BRIDGES.values()) {
                try {
                    bridge.close();
                } catch (Throwable ignored) {
                }
            }
            DEXKIT_BRIDGES.clear();
        }
    }

    private boolean isTinkerClassLoader(ClassLoader classLoader) {
        if (classLoader == null) return false;
        String text = String.valueOf(classLoader);
        return text.contains("/tinker/") || text.contains("DelegateLastClassLoader");
    }
}

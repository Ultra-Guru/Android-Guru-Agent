package com.arox.agent.ui.screen.settings

import android.content.Context

import com.arox.agent.R
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.arox.agent.core.code.subagent.SubAgentSettings
import com.arox.agent.core.llm.*
import com.arox.agent.core.logging.AppLogger
import com.arox.agent.core.logging.LogCategory
import com.arox.agent.permission.PermissionMode
import com.arox.agent.permission.PermissionRule
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 设置中心持久化层（单一可信源）。
 *
 * 取代原先散落在 SettingsViewModel / LlmModule 中的零散 SharedPreferences 读写，
 * 统一以 JSON 序列化保存：
 *  - 模型 Profile 列表（[ModelProfile]）
 *  - Provider 列表（[ProviderConfig]）
 *  - 多模型角色映射（[ModelRoleConfig]）
 *  - Agent 运行参数（[AgentSettings]）
 *
 * 首次启动注入内置 Provider + 默认 Profile，并把旧版散装 Key（llm_base_url 等）
 * 迁移为一个 Custom Profile，保证老用户配置不丢。
 *
 * #853：内存态不再只在进程启动时加载一次 —— [reloadFromDisk] 供备份导入
 * 完成后热回灌（同一加载路径），防止陈旧快照覆写刚导入的配置。
 */
@Singleton
class SettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("apex_settings", Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    /**
     * API Key 的加密存储（AES-256-GCM + AES-256-SIV，由 Android Keystore 主密钥保护）。
     *
     * 背景：旧实现把 Provider 的 `apiKeys` 连同其它字段一起明文 JSON 落盘在
     * `apex_settings` 里 —— 只要设备被 root 或做一次 adb backup，Key 就裸奔。
     * 现在 Key **只**存在于此处，内存中保留一份副本供 [LlmConfig] 构建使用。
     */
    private val appContext: Context get() = context.applicationContext

    private val securePrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context, PREF_SECURE, masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // 极少数设备 Keystore 初始化失败：退化为普通 SP，宁可不加密也绝不让配置丢失。
            // #257：降级不再静默 —— 留一条 WARN（诊断与安全审计可见），
            // 与 GithubTokenManager / EncryptedPrefsVaultStore 的告警口径对齐。
            runCatching {
                AppLogger.instance.warn(
                    LogCategory.SYSTEM, "SettingsRepository",
                    "EncryptedSharedPreferences 初始化失败，LLM API Key 将以明文存储" +
                        "（${e.javaClass.simpleName}: ${e.message}）—— 建议在系统设置中" +
                        "清除应用数据后重新配置"
                )
            }
            context.getSharedPreferences(PREF_SECURE_FALLBACK, Context.MODE_PRIVATE)
        }
    }

    private val _profiles = MutableStateFlow(emptyList<ModelProfile>())
    val profiles: StateFlow<List<ModelProfile>> = _profiles.asStateFlow()

    private val _providers = MutableStateFlow(emptyList<ProviderConfig>())
    val providers: StateFlow<List<ProviderConfig>> = _providers.asStateFlow()

    private val _roles = MutableStateFlow(ModelRoleConfig())
    val roles: StateFlow<ModelRoleConfig> = _roles.asStateFlow()

    private val _agentSettings = MutableStateFlow(AgentSettings())
    val agentSettings: StateFlow<AgentSettings> = _agentSettings.asStateFlow()

    // ── B0-BUG-01:损坏检测(设置首页横幅数据源)──
    // 解析失败的存储域清单;这些域在本次进程内**禁止写回**(见 init 写盘纪律),
    // 原始串已保留到 corrupt_backup_* 键 —— 一次 JSON 损坏不再把用户配置
    // 永久抹成默认值,修复/导入备份后可完整恢复。
    private val corruptKeys = LinkedHashSet<String>()
    private val _dataCorruption = MutableStateFlow<List<String>>(emptyList())
    val dataCorruption: StateFlow<List<String>> = _dataCorruption.asStateFlow()

    private fun onCorrupt(key: String, raw: String) {
        if (corruptKeys.add(key)) {
            // 原始串备份键永不覆盖(时间戳后缀),诊断/手工恢复入口。
            prefs.edit()
                .putString("corrupt_backup_" + key + "_" + System.currentTimeMillis(), raw)
                .apply()
            _dataCorruption.value = corruptKeys.toList()
            AppLogger.instance.error(
                LogCategory.SYSTEM, "SettingsRepository",
                "配置域解析失败，已保留原始数据并禁用该域写回：$key"
            )
        }
    }

    /**
     * 本轮解析成功的域从损坏登记表摘除（#853：导入备份把损坏域修复后，
     * 首页损坏横幅即时消退、该域写回重新可用）。键从未登记过则为纯空操作。
     */
    private fun onDomainRecovered(key: String) {
        if (corruptKeys.remove(key)) {
            _dataCorruption.value = corruptKeys.toList()
            AppLogger.instance.info(
                LogCategory.SYSTEM, "SettingsRepository",
                "配置域已恢复，撤销损坏横幅并重新启用写回：$key"
            )
        }
    }

    init {
        // 所有状态流声明完成后，统一执行加载 / 种子 / 迁移。
        // B0-BUG-01/06 写盘纪律：只在「首次种子（键不存在）」或「迁移发生」
        // 时落盘，解析失败的损坏域一律禁写（旧实现无条件四连写 —— 解析失败
        // → 回退默认值 → 写回 = 一次文件损坏把用户配置永久重置）。
        //
        // #861：本 init 只做**廉价**加载（四个 JSON 键读取 + 守卫迁移），
        // 绝不触碰 securePrefs —— 旧实现两处 migrateAndHydrateApiKeys 会在
        // Application.onCreate 主线程强制初始化 EncryptedSharedPreferences
        // （MasterKey Keystore 密码学 + 首次落盘），冷启动被钉死 + StrictMode
        // 磁盘违例。密钥迁移/回填改经 [ensureHydrated]：ApexApp 启动后台预热
        // + defaultLlmConfig / getProviderApiKey 首次访问兜底（幂等）。
        val freshProviders = !prefs.contains(KEY_PROVIDERS)
        val freshProfiles = !prefs.contains(KEY_PROFILES)
        val freshRoles = !prefs.contains(KEY_ROLES)
        val freshAgent = !prefs.contains(KEY_AGENT)

        val legacyMigrated = loadFromDisk()

        // B0-BUG-02:迁移完成的旧版本用户补一次旧散装键清扫(旧实现迁移后
        // 只置标记不删键,明文 Key 永久留在 apex_settings)。
        clearLegacyKeysIfMigrated()

        if (freshProviders || legacyMigrated) persistProviders()
        if (freshProfiles || legacyMigrated) persistProfiles()
        if (freshRoles || legacyMigrated) persistRoles()
        if (freshAgent || legacyMigrated) persistAgentSettings()
    }

    // ── #861：密钥迁移/回填的懒触发（幂等）──────────────────────

    /** 幂等标记：ensureHydrated 已完成（读写都在 [hydrationLock] 内）。 */
    @Volatile
    private var hydrated = false

    private val hydrationLock = Any()

    /**
     * #861：密钥迁移 + 回填的懒触发点（旧行为 = init 主线程强制执行）。
     *
     * 触发面（三层，首层命中后其余为纯 no-op）：
     *  1. ApexApp 启动即后台预热（appScope + Dispatchers.IO）—— 常规路径
     *     下 MainActivity 首帧前已完成，主线程冷启动零 Keystore 开销；
     *  2. [defaultLlmConfig] 首次调用（LlmModule 构建客户端的入口）——
     *     预热未完而用户已发消息的极端窗口下兜底；
     *  3. [getProviderApiKey] 首次调用（设置页密钥状态展示）。
     *
     * 语义保持：与旧 init 内联版完全同源（[migrateAndHydrateApiKeys]），
     * 幂等且线程安全（双重检查 + [hydrationLock]）。
     */
    fun ensureHydrated() {
        if (hydrated) return
        synchronized(hydrationLock) {
            if (hydrated) return
            // 先置位再迁移 —— migrateAndHydrateApiKeys 内部经 getProviderApiKey
            //（#861 兜底触发面）重入本函数；hydrated 已置位时重入即短路，
            // 否则 ensureHydrated → migrate → getProviderApiKey → ensureHydrated
            // 无限递归（StackOverflowError，合并验证实测）。
            hydrated = true
            _providers.value = migrateAndHydrateApiKeys(_providers.value)
        }
    }

    /** #853：串行化并发的 [reloadFromDisk]（连续导入 / 重入保护）。 */
    private val reloadMutex = Mutex()

    /**
     * #853 备份恢复热回灌：重读磁盘上同一份 4 键并整体刷新内存 StateFlow。
     *
     * 背景：BackupManager.import 只写 SharedPreferences —— 本仓库内存态
     * 原先只在进程启动时加载一次，恢复后用户**编辑任意一项设置**都会触发
     * persist* 系列把陈旧内存快照整体写回（persistProviders 尤其会抹掉刚
     * 导入的 Provider 列表）。导入完成后立即调用本方法回灌内存态，恢复
     * 即时生效，无需重启、也不再需要「重启才完全生效」的用户提示。
     *
     * 与 init 的对齐与差异：
     *  - 与 init 共用 [loadFromDisk] 同一加载路径（含守卫迁移，见其 KDoc）；
     *  - **不落盘**：reload 的前置契约是 4 键刚被导入写入（键必然存在），
     *    init 的「首次种子补写四键」不适用，写盘纪律（见 init）禁止无谓回写；
     *  - 本轮解析成功的域会从损坏登记表（B0-BUG-01 横幅数据源）中摘除 ——
     *    「导入备份修复损坏域」后横幅即时消退。
     *
     * 线程模型：suspend 但内部不切调度器（SP 读为同进程内存一致；首次触达
     * securePrefs 时 EncryptedSharedPreferences 初始化较慢，调用方
     * BackupManager.import 已在 Dispatchers.IO 上）；[reloadMutex] 串行化
     * 并发 reload。常规增改（upsert / delete / persist）保持既有约定
     * （UI 主线程调用），不纳入本锁 —— reload 与用户编辑的交错窗口由导入
     * 流程的 importing 态（按钮全禁用）挡住。
     */
    suspend fun reloadFromDisk() {
        reloadMutex.withLock {
            loadFromDisk()
        }
        AppLogger.instance.info(
            LogCategory.SYSTEM, "SettingsRepository",
            "备份恢复热回灌：设置内存态已从磁盘重读" +
                "（providers=${_providers.value.size}, profiles=${_profiles.value.size}）"
        )
    }

    /**
     * 从 SharedPreferences 重读 4 个持久化键 → 守卫迁移 → 回灌全部内存
     * StateFlow。init（首启加载）与 [reloadFromDisk]（备份恢复回灌）共用
     * 同一加载路径，行为完全一致。
     *
     * 迁移全部幂等 / 键存在性守卫，二次调用零副作用（reload 可安全复用）：
     *  - [migrateLegacyConfig]：llm_api_key 旧散装键不存在或 legacy_migrated_v2
     *    标记已置位即短路（备份文件不含旧散装键，导入后必走短路分支）；
     *  - 密钥迁移/回填（migrateAndHydrateApiKeys）**不在本路径** —— #861 将
     *    其延迟到 [ensureHydrated] 懒触发（init/reload 零 Keystore 触碰，
     *    冷启动主线程不再被 EncryptedSharedPreferences 初始化钉死）。
     *
     * @return 旧散装配置本轮是否发生迁移（init 依此决定是否补写四键种子）。
     */
    private fun loadFromDisk(): Boolean {
        var provs = readProviders() ?: ModelProfileDefaults.builtInProviders
        val profs = (readProfiles(provs) ?: ModelProfileDefaults.defaultProfiles(provs)).toMutableList()
        val legacyMigrated = migrateLegacyConfig(profs, provs) { newProvs -> provs = newProvs }
        _providers.value = provs
        _profiles.value = profs
        _roles.value = readRoles(profs) ?: ModelProfileDefaults.defaultRoles(profs)
        _agentSettings.value = readAgentSettings()
        return legacyMigrated
    }

    // ── 查询辅助 ───────────────────────────────────────────────
    fun getProfile(id: String): ModelProfile? = _profiles.value.firstOrNull { it.id == id }
    fun getProvider(id: String): ProviderConfig? = _providers.value.firstOrNull { it.id == id }

    fun defaultProfile(): ModelProfile {
        val list = _profiles.value
        return list.firstOrNull { it.isDefault }
            ?: list.firstOrNull()
            ?: ModelProfile(id = "fallback", name = "未配置", providerId = "", modelId = "")
    }

    fun defaultProvider(): ProviderConfig? = getProvider(defaultProfile().providerId)

    // ── API Key：加密存储 ───────────────────────────────────────
    /** 读取某个 Provider 的 API Key（密文；无则返回空串而非 null，便于直接判空）。 */
    fun getProviderApiKey(providerId: String): String {
        if (providerId.isBlank()) return ""
        ensureHydrated()
        // B0-BUG-02:明文旧键回退已随迁移清扫移除 —— Key 只在加密区
        // (Keystore 降级设备上 securePrefs 为 fallback SP,仍由此单点读取)。
        return securePrefs.getString(KEY_PROVIDER_KEY + providerId, null).orEmpty()
    }

    /**
     * 写入某个 Provider 的 API Key —— 用户手输的唯一入口。
     *
     * 同时把内存副本的 `apiKeys` 同步更新，保证 [defaultLlmConfig] /
     * ModelRuntime 在**不重启 App**的前提下立刻用上新 Key。
     */
    fun setProviderApiKey(providerId: String, apiKey: String) {
        if (providerId.isBlank()) return
        val trimmed = apiKey.trim()
        securePrefs.edit().putString(KEY_PROVIDER_KEY + providerId, trimmed).apply()
        // 清理历史遗留的明文副本
        if (prefs.contains(KEY_PROVIDER_KEY + providerId)) {
            prefs.edit().remove(KEY_PROVIDER_KEY + providerId).apply()
        }
        val idx = _providers.value.indexOfFirst { it.id == providerId }
        if (idx >= 0) {
            val list = _providers.value.toMutableList()
            list[idx] = list[idx].copy(
                apiKeys = if (trimmed.isBlank()) emptyList() else listOf(trimmed)
            )
            _providers.value = list
        }
    }

    /**
     * 明文 Key → 加密存储迁移 + 启动时回填。
     *
     * - Provider 列表里若还带着明文 `apiKeys`（旧版本落盘），写入加密区；
     * - 随后无论 Key 来自加密区还是已迁移，都回填到内存副本（供请求使用）；
     * - 返回的列表不含明文 Key —— 真正落盘时还会由 [providersForPersist] 二次剥离。
     */
    private fun migrateAndHydrateApiKeys(providers: List<ProviderConfig>): List<ProviderConfig> =
        providers.map { prov ->
            prov.apiKeys.firstOrNull { it.isNotBlank() }?.let { plain ->
                securePrefs.edit().putString(KEY_PROVIDER_KEY + prov.id, plain).apply()
                if (prefs.contains(KEY_PROVIDER_KEY + prov.id)) {
                    prefs.edit().remove(KEY_PROVIDER_KEY + prov.id).apply()
                }
            }
            val stored = getProviderApiKey(prov.id).trim()
            prov.copy(apiKeys = if (stored.isBlank()) emptyList() else listOf(stored))
        }

    /** 由「默认模型 Profile + 其 Provider」派生运行时 [LlmConfig]，供引擎 / 测试连接使用。 */
    fun defaultLlmConfig(): LlmConfig {
        // #861：密钥回填懒触发兜底（预热未完的极端窗口下，发消息前必须完成）。
        ensureHydrated()
        val profile = defaultProfile()
        val provider = getProvider(profile.providerId)
        return LlmConfig.fromProfile(profile, provider)
    }

    // ── Profile 增改 ───────────────────────────────────────────
    fun upsertProfile(profile: ModelProfile) {
        val list = _profiles.value.toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list.add(profile)
        _profiles.value = list
        persistProfiles()
    }

    fun deleteProfile(id: String) {
        // 不允许删除最后一个
        if (_profiles.value.size <= 1) return
        val wasDefault = _profiles.value.firstOrNull { it.id == id }?.isDefault == true
        val list = _profiles.value.filter { it.id != id }.toMutableList()
        if (wasDefault) list[0] = list[0].copy(isDefault = true)
        _profiles.value = list
        // 清理角色映射中对该 Profile 的引用
        var r = _roles.value
        fun String.orPrimary() = if (this == id) (list.firstOrNull()?.id ?: "") else this
        r = r.copy(
            primaryProfileId = r.primaryProfileId.orPrimary(),
            visionProfileId = r.visionProfileId.orPrimary(),
            reasoningProfileId = r.reasoningProfileId.orPrimary(),
            fastProfileId = r.fastProfileId.orPrimary(),
            summaryProfileId = r.summaryProfileId.orPrimary(),
        )
        _roles.value = r
        persistProfiles()
        persistRoles()
    }

    fun duplicateProfile(id: String) {
        val src = getProfile(id) ?: return
        // B1-BUG-07:UUID 替代毫秒时间戳 —— 同一毫秒内连续复制/新建不再冲突;
        // 副本名走资源化文案(旧 "(副本)" 中文硬编码在英文环境露出)。
        val copy = src.copy(
            id = "profile_" + java.util.UUID.randomUUID(),
            name = appContext.getString(R.string.settings_profile_copy_suffix, src.name),
            isDefault = false
        )
        upsertProfile(copy)
    }

    fun setDefaultProfile(id: String) {
        _profiles.value = _profiles.value.map { it.copy(isDefault = it.id == id) }
        persistProfiles()
    }

    /**
     * #853 — 从 SharedPreferences 重读四域并回灌内存 StateFlow。
     *
     * 恢复/导入路径（BackupManager.import）直写 SP；而本仓库全部持久化都
     * 源自内存快照整体写回（persist*，无任何 reload 通道）——不回灌时，
     * 恢复后任意一次设置编辑（upsertProvider / updateRoles /
     * updateAgentSettings…）会把**恢复前的陈旧快照**写回对应键，刚导入的
     * providers / profiles / roles / agent 设置（含 permissionMode 等安全
     * 相关配置）被静默回滚。导入方在写盘成功后立即调用本方法。
     *
     * 语义（逻辑核 [parseReloadDomains]，可纯 JVM 单测）：
     * - 键存在且解析成功 → 回灌该域；
     * - 键缺失（导入 bundle 未携带）→ 维持当前内存值；
     * - 解析失败 → 经 [onCorrupt] 留痕（保留原始串 + 本进程禁写）并维持
     *   当前内存值 —— 不把用户带回默认态，与 init 的损坏纪律一致；
     * - 不做种子/迁移写盘（键已由导入方写入；legacy 迁移已在 init 完成）；
     * - providers 走 [migrateAndHydrateApiKeys]（导入侧落盘的是脱敏副本，
     *   内存副本从加密区补 Key —— 与 init 同一条水合管线）。
     */
    fun reload() {
        val reload = parseReloadDomains(
            rawProviders = prefs.getString(KEY_PROVIDERS, null),
            rawProfiles = prefs.getString(KEY_PROFILES, null),
            rawRoles = prefs.getString(KEY_ROLES, null),
            rawAgent = prefs.getString(KEY_AGENT, null),
            current = SettingsDomains(
                providers = _providers.value,
                profiles = _profiles.value,
                roles = _roles.value,
                agentSettings = _agentSettings.value
            ),
            json = json
        )
        reload.corruptKeys.forEach { key ->
            val raw = prefs.getString(key, null) ?: return@forEach
            onCorrupt(key, raw)
        }
        _providers.value = migrateAndHydrateApiKeys(reload.domains.providers)
        _profiles.value = reload.domains.profiles
        _roles.value = reload.domains.roles
        _agentSettings.value = reload.domains.agentSettings
    }

    // ── Provider 增改 ──────────────────────────────────────────
    fun upsertProvider(provider: ProviderConfig) {
        // Key 一旦出现在 incoming 里就立即入加密区，绝不随 Provider 一起明文落盘
        provider.apiKeys.firstOrNull { it.isNotBlank() }?.let { setProviderApiKey(provider.id, it) }
        val key = getProviderApiKey(provider.id)
        val sanitized = provider.copy(
            apiKeys = if (key.isBlank()) emptyList() else listOf(key)
        )
        val list = _providers.value.toMutableList()
        val idx = list.indexOfFirst { it.id == sanitized.id }
        if (idx >= 0) list[idx] = sanitized else list.add(sanitized)
        _providers.value = list
        persistProviders()
    }

    fun deleteProvider(id: String) {
        val prov = getProvider(id) ?: return
        if (prov.isBuiltIn) return
        // 把挂载在该 Provider 下的 Profile 改为「无 Provider」（避免悬空引用）
        _profiles.value = _profiles.value.map {
            if (it.providerId == id) it.copy(providerId = "") else it
        }
        _providers.value = _providers.value.filter { it.id != id }
        // 连同存储的 Key 一起清掉（不含 Key 的残留密文就是密钥泄漏面）
        securePrefs.edit().remove(KEY_PROVIDER_KEY + id).apply()
        prefs.edit().remove(KEY_PROVIDER_KEY + id).apply()
        persistProviders()
        persistProfiles()
    }

    // ── 角色映射 ───────────────────────────────────────────────
    fun updateRoles(block: ModelRoleConfig.() -> ModelRoleConfig) {
        _roles.value = _roles.value.block()
        persistRoles()
    }

    // ── Agent 设置 ─────────────────────────────────────────────
    fun updateAgentSettings(block: AgentSettings.() -> AgentSettings) {
        _agentSettings.value = _agentSettings.value.block()
        persistAgentSettings()
    }

    // ── 持久化 ─────────────────────────────────────────────────
    private fun persistProfiles() =
        prefs.edit().putString(KEY_PROFILES, json.encodeToString(_profiles.value)).apply()

    /** Provider 的落盘副本：剥离全部 API Key（Key 只在加密区，见 [securePrefs]）。 */
    private fun providersForPersist(): List<ProviderConfig> =
        _providers.value.map { it.copy(apiKeys = emptyList()) }

    private fun persistProviders() =
        prefs.edit().putString(KEY_PROVIDERS, json.encodeToString(providersForPersist())).apply()

    private fun persistRoles() =
        prefs.edit().putString(KEY_ROLES, json.encodeToString(_roles.value)).apply()

    private fun persistAgentSettings() =
        prefs.edit().putString(KEY_AGENT, json.encodeToString(_agentSettings.value)).apply()

    // ── 加载 / 种子 / 迁移 ──────────────────────────────────────
    private fun readProviders(): List<ProviderConfig>? {
        val raw = prefs.getString(KEY_PROVIDERS, null) ?: return null
        val parsed = runCatching { json.decodeFromString<List<ProviderConfig>>(raw) }.getOrNull()
        if (parsed == null) onCorrupt(KEY_PROVIDERS, raw) else onDomainRecovered(KEY_PROVIDERS)
        return parsed
    }

    private fun readProfiles(providers: List<ProviderConfig>): List<ModelProfile>? {
        val raw = prefs.getString(KEY_PROFILES, null) ?: return null
        val parsed = runCatching { json.decodeFromString<List<ModelProfile>>(raw) }.getOrNull()
        if (parsed == null) onCorrupt(KEY_PROFILES, raw) else onDomainRecovered(KEY_PROFILES)
        return parsed
    }

    private fun readRoles(profiles: List<ModelProfile>): ModelRoleConfig? {
        val raw = prefs.getString(KEY_ROLES, null) ?: return null
        val parsed = runCatching { json.decodeFromString<ModelRoleConfig>(raw) }.getOrNull()
        if (parsed == null) onCorrupt(KEY_ROLES, raw) else onDomainRecovered(KEY_ROLES)
        return parsed
    }

    private fun readAgentSettings(): AgentSettings {
        val raw = prefs.getString(KEY_AGENT, null)
        if (raw != null) {
            val parsed = runCatching { json.decodeFromString<AgentSettings>(raw) }.getOrNull()
            if (parsed == null) onCorrupt(KEY_AGENT, raw) else onDomainRecovered(KEY_AGENT)
            parsed?.let { return migratePermissionDefaultBypass(it) }
        }
        // 兼容旧版散装 Key（仅保留仍在消费的 keepAlive；Agent 模式散装键
        // 已随模式移除，ignoreUnknownKeys 吞掉存量 JSON 里的 Agent 字段）
        return migratePermissionDefaultBypass(
            AgentSettings(keepAlive = prefs.getBoolean("agent_keep_alive", true))
        )
    }

    /**
     * 迁移旧版散装配置（llm_base_url 等）为一个 Custom Profile + Provider，并设为默认。
     * 通过 [onProvidersChanged] 回调把新增的 Provider 回传给调用方（init 中赋值给可变变量），
     * 避免在字段初始化顺序未确定的情况下直接改写 [_providers]。
     */
    private fun migrateLegacyConfig(
        profiles: MutableList<ModelProfile>,
        providers: List<ProviderConfig>,
        onProvidersChanged: (List<ProviderConfig>) -> Unit
    ): Boolean {
        val legacyKey = prefs.getString("llm_api_key", null)
        if (legacyKey.isNullOrBlank()) return false
        if (prefs.getBoolean(KEY_LEGACY_MIGRATED, false)) return false

        val baseUrl = prefs.getString("llm_base_url", "") ?: ""
        val model = prefs.getString("llm_model", "") ?: ""
        val temperature = prefs.getFloat("llm_temperature", 0.7f)
        val effort = ReasoningEffort.fromName(prefs.getString("llm_reasoning_effort", null))

        val customProvider = ProviderConfig(
            id = "migrated",
            displayName = "Migrated (旧配置)",
            baseUrl = baseUrl,
            apiKeys = listOf(legacyKey),
            isBuiltIn = false,
        )
        val migratedProfile = ModelProfile(
            id = "profile_migrated",
            name = "Migrated Config",
            providerId = customProvider.id,
            modelId = model,
            temperature = temperature,
            reasoningEffort = effort,
            isDefault = true,
        )
        // 旧的默认 Profile 取消默认
        val idx = profiles.indexOfFirst { it.isDefault }
        if (idx >= 0) profiles[idx] = profiles[idx].copy(isDefault = false)
        profiles.add(migratedProfile)
        onProvidersChanged(providers + customProvider)
        // B0-BUG-02:迁移体完成(旧配置已进 Profile/Provider,Key 经
        // migrateAndHydrateApiKeys 进加密区)——旧散装键立即清除,明文 Key
        // 不再留在 apex_settings(adb backup / 备份导出不再带得出去)。
        clearLegacyKeys()
        prefs.edit().putBoolean(KEY_LEGACY_MIGRATED, true).apply()
        return true
    }

    /** 旧版本迁移用户的一次性补清扫(旧实现只置标记不删键;幂等)。 */
    private fun clearLegacyKeysIfMigrated() {
        if (prefs.getBoolean(KEY_LEGACY_MIGRATED, false)) clearLegacyKeys()
    }

    private fun clearLegacyKeys() {
        prefs.edit()
            .remove("llm_api_key")
            .remove("llm_base_url")
            .remove("llm_model")
            .remove("llm_temperature")
            .remove("llm_reasoning_effort")
            .apply()
    }

    companion object {
        private const val KEY_PROFILES = "model_profiles_v2"
        private const val KEY_PROVIDERS = "model_providers_v2"
        private const val KEY_ROLES = "model_roles_v2"
        private const val KEY_AGENT = "agent_settings_v2"
        private const val KEY_LEGACY_MIGRATED = "legacy_migrated_v2"

        /** 加密 Preference 文件名 */
        private const val PREF_SECURE = "apex_secure_settings"
        /** Keystore 不可用时的退化文件名 */
        private const val PREF_SECURE_FALLBACK = "apex_secure_settings_fallback"
        /** API Key 前缀键名（拼接 providerId） */
        private const val KEY_PROVIDER_KEY = "provider_api_key_"
    }
}


/**
 * 工具权限模式兼容迁移（S-03 语义反转：不再自动提权）。
 *
 * 历史：2026-10 曾按用户反馈把默认档 DEFAULT → BYPASS，并对恰好停在旧默认
 * DEFAULT 的存量用户做「一次性翻转」—— 这等价于在用户无感知的情况下把
 * 权限从「高危询问」静默升到「全自动」，违反最小授权（S-03 修复对象）。
 *
 * 现状（S-03）：
 * - 新默认档回到 [PermissionMode.DEFAULT]（见 AgentSettings.permissionMode）；
 * - 本迁移绝不改变 permissionMode：已停在 BYPASS 的存量用户保持不动
 *   （无法区分「被旧迁移翻上去」与「显式选择」，反向翻转同样是无感知
 *   变更 —— 想收紧的用户可在 设置 → 工具权限 切回；新切 BYPASS 需二次
 *   确认，见 PermissionSettingsSection）；
 * - 尚未跑过旧迁移（flag=false）的 DEFAULT 用户不再被翻转（自动提权
 *   路径就此关闭）；
 * - [AgentSettings.permissionBypassMigrated] 仅作「迁移系统已运行」标记
 *   落位（幂等短路），字段保留是为存量 JSON 向后兼容。
 *
 * 文件级 internal（非成员 private）：纯函数、零 Android 依赖，单测
 * （PermissionDefaultBypassMigrationTest）直接调用。
 */
internal fun migratePermissionDefaultBypass(settings: AgentSettings): AgentSettings {
    if (settings.permissionBypassMigrated) return settings
    return settings.copy(permissionBypassMigrated = true)
}

/**
 * #853 — 四域内存快照（[parseReloadDomains] 的进出参数）。
 *
 * internal：同包纯 JVM 单测（SettingsReloadTest）直接构造。
 */
internal data class SettingsDomains(
    val providers: List<ProviderConfig>,
    val profiles: List<ModelProfile>,
    val roles: ModelRoleConfig,
    val agentSettings: AgentSettings,
)

/**
 * #853 — [SettingsRepository.reload] 的纯逻辑核（可单测）。
 *
 * 逐域规则：键 null（bundle 未携带）或解析失败 → **维持当前内存值**
 * （返回原引用；损坏键名收进 [SettingsReload.corruptKeys] 供调用方
 * onCorrupt 留痕）；解析成功 → 回灌解析值（agent 域顺手走
 * [migratePermissionDefaultBypass]，与 init 读侧同一条迁移）。
 */
internal fun parseReloadDomains(
    rawProviders: String?,
    rawProfiles: String?,
    rawRoles: String?,
    rawAgent: String?,
    current: SettingsDomains,
    json: Json
): SettingsReload {
    val corrupt = mutableListOf<String>()

    val providers = rawProviders?.let { raw ->
        runCatching { json.decodeFromString<List<ProviderConfig>>(raw) }.getOrNull()
    } ?: current.providers.also { if (rawProviders != null) corrupt += "model_providers_v2" }

    val profiles = rawProfiles?.let { raw ->
        runCatching { json.decodeFromString<List<ModelProfile>>(raw) }.getOrNull()
    } ?: current.profiles.also { if (rawProfiles != null) corrupt += "model_profiles_v2" }

    val roles = rawRoles?.let { raw ->
        runCatching { json.decodeFromString<ModelRoleConfig>(raw) }.getOrNull()
    } ?: current.roles.also { if (rawRoles != null) corrupt += "model_roles_v2" }

    val agent = rawAgent?.let { raw ->
        runCatching { json.decodeFromString<AgentSettings>(raw) }.getOrNull()
            ?.let { migratePermissionDefaultBypass(it) }
    } ?: current.agentSettings.also { if (rawAgent != null) corrupt += "agent_settings_v2" }

    return SettingsReload(SettingsDomains(providers, profiles, roles, agent), corrupt)
}

/** [parseReloadDomains] 的结果：回灌后的四域 + 解析失败的键名。 */
internal data class SettingsReload(
    val domains: SettingsDomains,
    val corruptKeys: List<String>,
)

/**
 * 运行参数（Agent 模式移除后的收敛版：只保留 Coding 工位与通用层仍在
 * 消费的字段；Agent 聊天专属字段——执行模式/思考档位/预设/角色激活/
 * 重试与循环防护/反思规划——已随模式删除，存量 JSON 由
 * ignoreUnknownKeys 静默吞掉）。
 *
 * 字段中已真正打通到引擎配置（[com.arox.agent.core.engine.AgentConfig]，
 * DI 一次性快照，设置变更需重启应用生效）的有：
 * toolCallParallelism / maxContextTokens / compressionThreshold /
 * preserveRecentTurns / maxToolOutputLength / rateLimit* / subagent /
 * permissionMode / permissionRules / coding*（streaming / temperature
 * 则来自选中的模型 Profile）。
 */
@kotlinx.serialization.Serializable
data class AgentSettings(
    /**
     * v1.5 Coding 屏思考逻辑（双引擎路由）："" / "deep_dive" = 深潜
     * （自研七档思考，v1.2 既有行为）；"standard" = 标准（业界标准 Agent
     * 任务循环：画像/权限门/子代理/压缩）。Coding 屏右上角选择器写入，
     * CodeViewModel init 恢复（DualLogicCodeEngine.switchLogic 运行时路由）。
     */
    val codeThinkingLogic: String = "",
    /**
     * P99：上下文治理档位（0 = 宿主默认未开启；3/5/8/10/15/20/30/50/100 =
     * ContextPreset.keepLastN 白名单值。ContextPolicySet 写入、ContextPolicyGet
     * 回读；下轮生效）。旧持久化 JSON 反序列化零迁移（默认 0）。
     */
    val contextPolicyPreset: Int = 0,
    /**
     * v1.2 Coding 模式思考档位（持久化）："" = 未设置（回退 STANDARD）；
     * "auto" = AUTO 自适应；其余 = ThinkingLevel 枚举名小写
     * （none/light/standard/deep/maximum/ultracode/apexcode）。
     * Coding 页选择器写入，CodeViewModel init 恢复（updateThinkingLevel
     * 双通道运行时生效，无需重启）。
     */
    val codeThinkingLevel: String = "",
    /**
     * #197 Coding 屏执行模式："" / "build" = BUILD（边想边做）；
     * "plan" = PLAN（先出完整计划，确认后执行）；
     * "goal" = GOAL（目标验收循环）。CodeViewModel init 恢复 + setMode
     * 双通道运行时生效。
     */
    val codeExecutionMode: String = "",
    /**
     * 任务剧本自动挂载档（task-playbooks）："off" = 不自动识别（仅手动/
     * 工具通道）；"suggest" = 识别命中弹建议条（默认）；"auto" = 静默
     * 挂载（chip 可卸载）。模板工坊 Coding 页剧本区写入；识别器发送前
     * 消费（CodePlaybookController.prepareForRun）。旧 JSON 零迁移。
     */
    val playbookAutoMount: String = "suggest",
    /**
     * ═══ 工具循环 v2（引擎已真接线）═══
     *
     * 单轮并行执行上限：模型一次返回多个 tool_calls 时，同轮最多几个**同时
     * 执行**（1..8，1 = 顺序执行）。请求参数侧的 parallel_tool_calls 开关
     * 在 ModelProfile（两者正交：那个控制模型**能不能**一轮发多个调用，
     * 这个控制引擎**怎么执行**它们）。高并发下终端类工具输出会交错，
     * 追求确定性逐个执行请保持 1。
     */
    val toolCallParallelism: Int = 1,

    /** 后台服务保活（ApexCoreService = TerminalRuntime 生命周期宿主；#236）。 */
    val keepAlive: Boolean = true,

    /**
     * v1.4.4 #4：任务完成通知（✅已接线——引擎完成钩子）。App 在后台时
     * 任务/轮次跑完发系统通知（高优先级渠道，5 分钟自动消失，前台静音）；
     * 关闭则永不打扰。
     */
    val taskCompletionNotify: Boolean = true,

    /**
     * 自动更新补丁总开关（关于页「软件更新」面板顶部）。
     *
     * 开启：
     * - App 启动静默检查更新（ApexRoot 门控）→ 发现新版弹「发现新版本」；
     * - 命中新版后**自动在后台下载增量补丁**（应用级流水线 + 断点续传，
     *   UpdateCenter 门控 —— 手动检查同样触发）；下载完成后补丁在关于页
     *   就绪展示，用户点「更新」拉起系统安装器完成补丁更新（安装时机
     *   始终由用户点击主导）。
     *
     * 关闭后：
     * - App 启动不再静默检查更新（ApexRoot 门控）→ 无新版本浮窗；
     * - 关于页进入也不再自动检查（UpdatePanel 门控；手动「检查更新」
     *   按钮仍可用 —— 显式操作不受限）；
     * - 后台零检查零下载，更新节奏完全手动。
     *
     * 默认关（用户要求：自动更新补丁改为 opt-in）。
     */
    val autoUpdateCheck: Boolean = false,

    /**
     * #218：聊天记忆自动摄取总开关（默认开，保持既有行为；记忆功能主仓库
     * 保留，设置 → 工作台 → 记忆）。
     *
     * 关闭后：对话内容不再自动沉淀到画像/近况/里程碑（含 LLM 蒸馏与
     * 启发式捕获），召回注入同步静默 —— 已有记忆不受影响，可在记忆页
     * 查看/删除。cs-mem UI 轨迹记忆（无障碍）不受此开关管辖（那是
     * 运行时操作轨迹，另一条链路）。
     */
    val chatMemoryCapture: Boolean = true,

    // ── 上下文压缩（对应引擎配置，重启应用/新会话后生效）──
    // Issue #222：本字段不再是水位条/压缩门的直接分母 —— 生效值改为当前默认
    // 模型 Profile 的 contextWindow（ModelProfile.effectiveContextWindow，切换
    // 模型时热更新）；此处仅作 Profile 窗口字段缺失/非法（≤0）时的回退值
    // （防分母塌 0）。
    val maxContextTokens: Int = 128_000,
    val compressionThreshold: Float = 0.8f,   // 0.5..0.95
    // 压缩三件套真接线（本轮）：默认值对齐 Coding 引擎原硬编码基准（6 轮 / 8000 字符），
    // 保证默认用户在接线后零行为漂移；此前引擎侧硬编码 6/8000、设置侧默认 5/2000 互相打架。
    val preserveRecentTurns: Int = 6,
    val maxToolOutputLength: Int = 8_000,

    // ── 界面 ──
    val themeMode: String = "system",         // system | dark | light
    val dynamicColor: Boolean = false,
    // 预设主题配色（mint | amber | coral | violet | ocean | rose | forest |
    // cyan | sunset | gold | crimson | lavender | magenta | lime | sakura |
    // matcha | peach | plum）；Dynamic Color 开启时被壁纸取色覆盖。
    // 见 ui/theme/ThemePalettes.kt。
    val accentPalette: String = "mint",
    /**
     * 全局界面风格（minimal | liquid_glass）—— 与深浅模式正交的外观维度：
     *  - minimal（默认）：极简黑白 —— 纯灰阶配色 + 扁平表面（玻璃体系
     *    整体短路），Dynamic Color / accentPalette 不参与；
     *  - liquid_glass：液态玻璃 —— 完整玻璃材质管线 + 18 套预设强调色。
     * 见 ui/theme/UiStyle.kt；设置中心「外观」分区切换，立即生效。
     */
    val uiStyle: String = "minimal",
    /**
     * 自定义背景图（SAF 持久授权的 content URI 字符串；空 = 不启用）。
     * 专属优化（见 ui/theme/BackgroundImage.kt）：降采样解码（大图不爆内存）+
     * 亮度自适应纱罩（按图片明暗自动加深/变浅保证文字可读）+ 按 URI 缓存
     * （一次解码全 App 复用）。设置入口：界面外观 → 自定义背景。
     */
    val backgroundImageUri: String = "",
    /** 背景纱罩强度 0.1..0.8（在自适应基数上的手动叠加；0 = 无纱罩交给自适应）。 */
    val backgroundDim: Float = 0.4f,
    val fontScale: Float = 1.0f,              // 0.8..1.4
    val showTimestamps: Boolean = true,

    // ── 语言 / 输入行为（界面层即时消费；语言切换由 MainActivity recreate 生效）──
    val language: String = "system",          // system | zh | en
    val sendKeyBehavior: String = "send",      // send | newline（Coding 输入框 IME 行为）

    // ── 新手引导 ──
    // 首次启动展示 Onboarding（欢迎/能力/权限/模型配置四页）；
    // 老版本升级用户也会看到一次（ignoreUnknownKeys 反序列化缺省 false），
    // 属预期行为 —— 引导页本身也承担新功能布道。
    val onboardingCompleted: Boolean = false,

    // ── 新手引导 v2（权限全量引导 + 工作区选择）──
    // 已完成的引导版本；低于引导页 OnboardingFlow.CURRENT_VERSION 时首启
    // 重新展示（v2 语义：老用户升级后重看一次，获知新权限步骤与工作区
    // 选择 —— onboardingCompleted 重看语义的版本化延续，字段缺省 0 对
    // 存量 JSON 向后兼容）。v3（Material 3 重做，版本 3）同理升级一次；
    // 「关于」页「重新查看新手引导」入口经回滚这两个字段（false / 0）生效。
    val onboardingVersion: Int = 0,
    // 工作区范围（引导第 4 页选择）："all" = 操控所有公共存储（默认）；
    // "folder" = 指定 SAF 文件夹。folderUri 是 takePersistableUriPermission
    // 持久化授权后的 tree URI 字符串（chaos-crash-audit C-09：不持久化的
    // content URI 重启即失效），folderName 仅显示用（从 documentId 解析）。
    // 引擎侧接线（文件工具按此收敛沙箱）见 docs/onboarding-permissions.md
    // 的 Phase 2 路线 —— 本 PR 先记录选择 + 就绪页回显。
    val workspaceScope: String = "all",
    val workspaceFolderUri: String = "",
    val workspaceFolderName: String = "",

    // ═══ Coding 专家角色（人设层 · 运行时可热切换，无需重启）═══
    // agentRoles 只存自定义角色；内置专家模板（AgentRole.CODING_EXPERTS，
    // 升级即最新且不可删）运行时合成。codeActiveRoleId 悬空/被删 →
    // activeCodingRole() 诚实回落全栈置顶。操作助手见 AgentRole.kt
    // （withRoleUpserted/withRoleRemoved/withCodingRoleActivated）。
    val agentRoles: List<AgentRole> = emptyList(),
    val codeActiveRoleId: String = AgentRole.BUILTIN_CODING_FULL_STACK_ID,

    // ═══ 角色专属技能开关（v1.9 Git 角色先行，用户规格「默认全开」）═══
    // skillId → false 的稀疏表：**缺席 = 默认开启**（默认全开语义在存储
    // 形态上就是稀疏的，升级新增技能天然全开）；true 永不落盘（重新开启
    // = 移除键）。开关面在模板工坊 → 角色详情（Git 角色 9 套专属技能），
    // 引擎侧注入经 CodeRoleController 人设通道（roleSkillToggles 变化即
    // 热重下人设）。操作助手见 GitRoleSkillSettings.kt。
    val roleSkillToggles: Map<String, Boolean> = emptyMap(),

    // ═══ 工具权限（v1.0 #155 业界标准式权限模式；S-03：默认档 DEFAULT）═══
    // 引擎执行器门控：模式（BYPASS/DEFAULT/ACCEPT_EDITS/PLAN）+ 按序首匹配
    // 规则三元组（ALLOW/ASK/DENY，pattern 支持尾缀星号通配，覆盖 Mcp*
    // 动态 id）。决策器见 PermissionDecider，门见 PermissionModeGate。
    // 历史：2026-10 曾按用户反馈把默认档改为 BYPASS（全自动）并对存量
    // DEFAULT 用户一次性翻转 —— 等于无感知自动提权（S-03 修复对象）。
    // 现状（S-03）：默认档回到 DEFAULT（高危/副作用类工具在 RiskAware-
    // ToolGate 弹确认）；BYPASS 保留但需用户在设置页显式开启（二次确认，
    // 见 PermissionSettingsSection），随时可关；存量 BYPASS 用户档位不动。
    val permissionMode: PermissionMode = PermissionMode.DEFAULT,
    val permissionRules: List<PermissionRule> = emptyList(),

    // 迁移系统运行标记（S-03：语义反转，仅幂等短路用 —— 见
    // [migratePermissionDefaultBypass]，不再触发任何档位变更）：存量 JSON
    // 缺省 false → 首启执行一次并置 true（与 onboardingVersion 同款版本化
    // 迁移惯例，字段缺省值对旧 JSON 向后兼容）。
    val permissionBypassMigrated: Boolean = false,

    // ═══ 行为规则（v1.1 #164 Rules 规则系统）═══
    // 全局规则：设置层持久化的自由文本，对所有工作区生效，注入系统提示词
    // "## Global Rules" 段（coding 模式经 additionalSystemContext 通道注入）。
    // 项目规则（AGENTS.md/CLAUDE.md/.cursorrules）不持久化，由 RulesProvider
    // 每轮从工作区即时发现。默认空串 = 无规则，向后兼容零迁移。
    val globalRules: String = "",

    // ═══ v3 子代理全面完善（预算/自定义类型可配置）═══
    // 此前全部硬编码（3 并发/300s/15 轮/8K），零可配置。接线：ToolModule
    // 构造 SubAgentRunner 时注入快照 provider；标准线库内派发器
    // 同款消费。自定义类型由 CodeTask 的 custom 类型 + custom_name 按名解析。
    val subagent: SubAgentSettings = SubAgentSettings(),

    // ═══ v3 GOAL 目标模式（Coding 屏 GOAL 模式默认值）═══
    // goalMaxRounds：新目标的默认验收轮次上限（创建对话框预填）。
    // goalVerifierEnabled：快速模型验收开关（关闭后信任主模型自评，省 token）。
    val goalMaxRounds: Int = 8,
    val goalVerifierEnabled: Boolean = true,

    // ═══ v4 Coding 模式级联选择器：三档自主级别（提问策略）═══
    // codeAutonomyLevel：Build 模式记忆的自主级别（interactive|semi|fully，
    // 默认交互式）；codeGoalAutonomyLevel：Goal 模式记忆（GoalSpec 启动时
    // 拍平快照并回写此处）。两模式各自记忆，切模式互不影响。
    val codeAutonomyLevel: String = "interactive",
    val codeGoalAutonomyLevel: String = "interactive",
    // codeFullAutoPreClarify：完全自主「开始前集中澄清」开关（默认关；
    // 切到其他自主级别时隐藏但保留状态，见 AutonomyLevel KDoc）。
    val codeFullAutoPreClarify: Boolean = false,

    // ═══ v3 Coding 工位增强 ═══
    // codeOutputMode：Coding 屏输出展示档（揭示时机维度）——"streaming"
    // （默认，实时渲染：逐字/逐胶囊流式）| "complete"（整段模式：生成中
    // 仅加载进度卡，run 收束后一次性渲染完整时间轴）。与 codeOutputStyle
    // （视觉形态维度）正交，两档均适用于两种风格。UI 渲染层开关（引擎/
    // 会话零参与），档位在每轮 run 开始时捕获（运行中改设置不打断��前轮）。
    // 见 ui/screen/code/CodeOutputMode.kt。
    // codeOutputStyle：Coding 屏输出风格——"timeline"（默认，经典胶囊
    // 时间轴：胶囊流水/同族折叠/实时代码窗）| "rikka"（Rikka 风格聊天式：
    // 用户右对齐气泡 + Markdown 结论 + 思考计时卡 + 工具调用聚合块，含
    // 技能/MCP 溯源标识与三分类聚合）。与 codeOutputMode（揭示时机）正交；
    // UI 渲染层开关（引擎/会话零参与），run 粒度捕获 + idle 期设置流实时
    // 同步。见 ui/screen/code/CodeOutputStyle.kt。
    // mcpScopeIsolation：MCP/技能复合工具按市场分级在引擎侧隔离的开关
    // （默认开；关闭后回到 v2 的全局可见行为）。
    val codeOutputMode: String = "streaming",
    val codeOutputStyle: String = "timeline",
    val mcpScopeIsolation: Boolean = true,

    // ═══ 部件级皮肤（PartSkin spec §7.2，v1.7）═══
    // partSkins：稀疏覆盖表 Part→Skin（"stream.thinking" -> "pale_liquid"），
    // **缺席 = 跟随上级**（与 roleSkillToggles 同款稀疏语义）；未知 key /
    // 非法组合在解析时回退 FOLLOW（不报错）。旧 JSON 无该字段 → 空 Map
    // → 走 §4 新默认皮肤列（思考卡/卡片族 = 浅白液态玻璃），零迁移兼容
    // （@Serializable + ignoreUnknownKeys + 全字段默认值，导出/备份自动带上）。
    // partSkinGlow：浅白玻璃光晕强度 0..1（0 = 纯白霜面，1 = 完整彩光，
    // 默认 0.35 微彩；越界读入 clamp）。
    // partSkinSchemaVersion：稀疏表结构版本号（未来 ID 重映射用；旧档
    // 缺省 0 → 走默认解析路径）。
    val partSkins: Map<String, String> = emptyMap(),
    val partSkinGlow: Float = 0.35f,
    val partSkinSchemaVersion: Int = 1,
    // ═══ 皮肤生效方式（PartSkin spec v1.3，FR-25）═══
    // skinApplyMode："auto"（默认，按设备分级解析：HIGH→立即 / MID·LOW→新
    // 对话）| "immediate"（空闲时立即生效；LOW 档被 resolvePolicy 硬拒）
    // | "on_new_chat"（v1.2 行为：仅会话边界生效）。设置项本身立即写盘，
    // 只决定后续皮肤变更的提升点，自身不触发换皮；缺省 "auto" → 旧 JSON
    // 零迁移。任务进行中（H-6）任何模式都冻结到收束后的第一个 idle 点。
    val skinApplyMode: String = "auto",

    /**
     * 屏幕安全防护（#857）：FLAG_SECURE 默认开 —— 窗口内容不进最近任务
     * 缩略图、系统截屏与录屏（终端输出 / 金库密钥页 / 聊天记录等敏感面
     * 均受保护）。代价是用户自己也无法截屏/录屏本应用（需截取终端或聊天
     * 内容时在设置 → 权限页「屏幕安全」临时关闭，关闭即时生效无需重启）。
     * 接线：MainActivity.onCreate 按当前值置位 window flag，并 collect 本
     * 流做运行期热切换。旧 JSON 缺省 true（升级即默认受保护）。
     */
    val secureScreen: Boolean = true,

    // ═══ v2.1.0 浏览器角色门禁（评审 B2）═══
    // browserRoleRestrictionEnabled：默认开 = 严格——普通会话不授予
    // browser-automation，browser_* 工具不可见不可调（计划层+RoleGate 三处强制）；
    // 关闭 = 所有会话默认授予 browser-automation（最小权限语义，无 ALL 全开）。
    // browserSensitiveAllowed：敏感 tier（execute_js/get_cookies/file_upload/
    // clear_data 四件套）的用户显式授权——即使专家角色已授，未开此开关仍不可调。
    val browserRoleRestrictionEnabled: Boolean = true,
    val browserSensitiveAllowed: Boolean = false,

    // ═══ #854 剪贴板桥门禁（安全默认：默认关）═══
    // clipboardBridgeEnabled：默认 false = 拒绝 —— LLM 工具（TerminalBridge
    // call clipboard / legacy Clipboard）与 PRoot guest 内任意进程（apexctl
    // clipboard，含 npm/pip 钩子）共用同一道门：get/set 一律结构化拒绝
    // （CLIPBOARD_ACCESS_DISABLED + 引导文案），密码管理器 OTP/收码不再零门槛
    // 直入模型上下文，set 静默投毒通道同步关闭。开启后 get/set 恢复（get 返回
    // 逐字剪贴板内容）；设置页开关（设置→代理与安全→权限），桥侧实时读取
    // （切开关即生效，无需重启）。
    val clipboardBridgeEnabled: Boolean = false,

    // ═══ 模型限速友好（只针对某些用户：有 RPM/TPM/日次数配额的厂商）═══
    // 默认全关 = 历史行为零变化。开启后的三根支柱：
    //  - rateLimitFriendly：总开关（设置 → 模型配置 → 限速友好）；
    //  - rateLimitMinIntervalMs：请求节流 —— 所有 LLM 请求（含压缩摘要/
    //    子代理/验收）发出前在 RateLimitGovernor 排队，相邻起点间隔不小于
    //    该值（llm-adapter 全局单点，无旁路）；
    //  - rateLimitRichPayload：每请求信息密度 —— 工具输出预算 ×2、保留
    //    近轮 +3、压缩阈值上浮（更晚压缩）—— 单请求携带更多上下文，
    //    用更少的请求完成同样的任务（AgentModule/CodeModule 拍平进引擎）。
    // 建议组合（设置页一键应用）：并行工具执行 ≥4（一轮多工具 = 少几轮
    // 请求）+ 上述两项。
    val rateLimitFriendly: Boolean = false,
    val rateLimitMinIntervalMs: Int = 4000,    // 0..60000（0 = 不节流间隔）
    val rateLimitRichPayload: Boolean = true,

    /**
     * 扩展自动同步（市场完全重构 PR-E）：开启后每次进程启动检查
     * `<filesDir>/extensions/extensions.json` 声明式清单 —— resolve 全部
     * spec，与锁文件（lock.json）比对版本漂移；**漂移/失败经系统通知提醒，
     * 不自动安装**（防 Agent 后续会话悄悄换版本 —— 重装需用户显式操作或
     * Agent 经 ExtensionSync update=true）。默认关（无清单时零开销）。
     * Agent 侧经 AgentSettingSet 可改（设置 JSON 字段直通）。
     */
    val extensionAutoSync: Boolean = false,

    // ═══ DCP 设备控制面（S07 feature flag）═══
    // 默认关 = 全仓行为与 main 完全一致（旧 19 个设备工具走原 shellExec 链，
    // DeviceOps 返回结构化 DCP_DISABLED 提示，不静默降级旧链 —— 审计链不断）。
    // 实时读取纪律：消费方（DeviceOpsExecutor / 旧工具委托）经
    // settingsRepository.agentSettings.value.dcpEnabled 每次调用即时读取，
    // 禁止构造期快照（对齐 PermissionMode / CommandPolicyStore 惯例）。
    val dcpEnabled: Boolean = false,

    // ═══ 推理内核（2026-12 思考逻辑重构）═══
    // classic = 经典 ReAct 主循环（默认）；mcode = Mcode SGC 内核（plan_delta 行动
    // 通道 + 验证器终态 + 收尾报告）。DI 快照语义：引擎构造时读取，重启生效。
    val reasoningKernel: String = "classic",
    // ═══ 手机操控（Phone* 工具族，2026-12）═══
    // 默认关 = 工具只进目录（ToolSearch 渐进披露），不并入请求、不注入操作指南；
    // 开启后 11 个 Phone 工具与 CORE 同待遇进请求。实时读取（每次调用取 value）。
    val phoneControlEnabled: Boolean = false,

    // 支付 / 银行 / 证券类应用默认「只观察不操作」；true = 放开这一组
    // （系统设置 / 权限页 / 安装器永远保护；密码框另有独立防线）。
    val phoneControlAllowSensitiveApps: Boolean = false,
)

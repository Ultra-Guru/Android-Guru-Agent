package com.apex.agent.ui.screen.templates

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.apex.agent.R
import com.apex.agent.core.code.experience.RoleExperience
import com.apex.agent.core.code.experience.RoleExperienceStore
import com.apex.agent.core.engine.templates.PromptTemplate
import com.apex.agent.core.engine.templates.PromptTemplateRegistry
import com.apex.agent.core.engine.templates.TemplateCategory
import com.apex.agent.core.engine.templates.TemplateScope
import com.apex.agent.core.engine.templates.runtime.TemplateActivation
import com.apex.agent.core.engine.templates.runtime.TemplateRuntime
import com.apex.agent.ui.language.LanguageManager
import com.apex.agent.ui.screen.settings.SettingsRepository
import com.apex.agent.ui.screen.settings.withRoleSkillToggled
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 「使用模板」对话框的状态机。
 *
 * @param template 目标模板（快照）
 * @param behaviorBound true = 已绑定代码行为（内置模板：分析附录可用）
 * @param manifestSummary 行为能力摘要（徽标 + 确定性说明；无行为为空）
 */
data class TemplateUseState(
    val template: PromptTemplate,
    val behaviorBound: Boolean,
    val manifestSummary: String,
    /** 变量当前值（对话框表单编辑中）。 */
    val variableValues: Map<String, String>,
    /** 生成结果（null = 未生成）。 */
    val generatedPrompt: String?,
    /** 生成时的注入说明（附录里带了几条确定性发现等）。 */
    val generationNotes: List<String>,
    /** 生成失败原因（缺必填等）。 */
    val error: String?
)

/**
 * 模板工坊 ViewModel —— Coding 提示词模板管理 + 「使用模板」运行时接线。
 *
 * - Coding 层：coding 域提示词模板（代码评审/测试用例等开发任务）；
 * - **使用模板（行为运行时）**：内置模板经 [TemplateRuntime] 走六阶段管线
 *   （确定性分析 → 附录注入），自定义模板走兜底行为（纯变量替换）——
 *   模板切换从「注入一段文本」升级为「装配一条分析管线」。
 */
@HiltViewModel
class TemplateStudioViewModel @Inject constructor(
    val settingsRepository: SettingsRepository,
    private val templateRegistry: PromptTemplateRegistry,
    private val templateRuntime: TemplateRuntime,
    // v1.9 角色经验卡：模板工坊 → 角色详情 → 经验卡列表/删除/清空。
    private val roleExperienceStore: RoleExperienceStore,
    // task-playbooks：「发送到 Coding 屏」手递手通道（PlaybookHandoffStore
    // 单例，Code 屏消费为待发送条 —— 补齐「使用模板」只有剪贴板的断环）。
    private val handoffStore: com.apex.agent.ui.screen.code.PlaybookHandoffStore,
    // #776：VM 提示文案按当前语言取词（组合外场景）。
    private val languageManager: LanguageManager
) : ViewModel() {

    /** v2.1.0：模板激活的角色授予入口（仅 isBuiltIn 模板可授——可信来源约束）。 */
    fun onTemplateActivatedForRole(template: PromptTemplate) {
        if (template.isBuiltIn && template.toolRole.isNotBlank()) {
            com.apex.agent.tools.BrowserRoleAuth.grantForSession(template.toolRole)
        }
    }

    /** 模板清单（内置在前）。 */

    private val _templates = MutableStateFlow<List<PromptTemplate>>(emptyList())
    val templates: StateFlow<List<PromptTemplate>> = _templates.asStateFlow()

    /** 正在编辑的模板（null = 编辑器关闭；id 空 = 新建）。 */
    private val _editing = MutableStateFlow<PromptTemplate?>(null)
    val editing: StateFlow<PromptTemplate?> = _editing.asStateFlow()

    /** 「使用模板」对话框状态（null = 关闭）。 */
    private val _useState = MutableStateFlow<TemplateUseState?>(null)
    val useState: StateFlow<TemplateUseState?> = _useState.asStateFlow()

    /** 一次性提示（保存/删除/使用结果）。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    init {
        // 注册表变更（同 VM 内的保存/删除/重播种）后刷新清单。
        // ★ 首载先播种内置模板（幂等：缺则补）再刷新 —— 修复全新安装模板
        //   工坊恒为空清单、切换「没有反应」的数据面根因。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { templateRegistry.reseedBuiltIns() }
                .onFailure { android.util.Log.w("TemplateStudio", "seed built-ins failed: ${it.message}") }
            refresh()
        }
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            _templates.value = templateRegistry.list()
                .sortedWith(compareByDescending<PromptTemplate> { it.isBuiltIn }.thenBy { it.id })
        }
    }

    fun openEditor(template: PromptTemplate?) {
        // 新建：固定 CODING scope。
        _editing.value = template ?: PromptTemplate(
            id = "",
            name = "",
            description = "",
            category = TemplateCategory.CODING,
            content = "",
            scope = TemplateScope.CODING
        )
    }

    fun closeEditor() {
        _editing.value = null
    }

    fun saveTemplate(template: PromptTemplate) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val toSave = if (template.id.isBlank()) {
                    template.copy(id = PromptTemplate.newId(), createdAt = System.currentTimeMillis())
                } else template
                templateRegistry.save(toSave)
            }.fold(
                onSuccess = {
                    _message.value = languageManager.getString(
                        R.string.template_studio_saved_fmt, template.name
                    )
                    _editing.value = null
                    refresh()
                },
                onFailure = {
                    _message.value = languageManager.getString(
                        R.string.template_studio_save_failed_fmt, it.message ?: ""
                    )
                }
            )
        }
    }

    fun deleteTemplate(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = templateRegistry.delete(id)
            _message.value = if (ok) {
                languageManager.getString(R.string.template_studio_deleted)
            } else {
                languageManager.getString(R.string.template_studio_builtin_not_deletable)
            }
            refresh()
        }
    }

    fun duplicateTemplate(template: PromptTemplate) {
        openEditor(
            template.copy(
                id = "",
                // #776：副本名后缀随应用语言。
                name = template.name + languageManager.getString(
                    R.string.template_studio_dup_suffix
                ),
                isBuiltIn = false
            )
        )
    }

    // ═══ 使用模板（行为运行时）═══

    /**
     * 打开「使用模板」：绑定行为能力摘要（内置模板显示徽标与确定性说明）。
     */
    fun openUse(template: PromptTemplate) {
        val manifest = templateRuntime.behaviorManifests()
            .firstOrNull { it.behaviorId == template.id }
        _useState.value = TemplateUseState(
            template = template,
            behaviorBound = manifest != null,
            manifestSummary = manifest?.let {
                "${it.displayName} · ${it.summary}"
            } ?: languageManager.getString(R.string.template_studio_custom_behavior),
            variableValues = template.variables.associate { variable ->
                variable.name to variable.defaultValue
            },
            generatedPrompt = null,
            generationNotes = emptyList(),
            error = null
        )
    }

    /** 对话框内修改变量值。 */
    fun updateUseVariable(name: String, value: String) {
        _useState.value = _useState.value?.let { state ->
            state.copy(
                variableValues = state.variableValues + (name to value),
                error = null
            )
        }
    }

    /** 关闭使用对话框。 */
    fun closeUse() {
        _useState.value = null
    }

    /**
     * 生成提示词：激活 → 组装（内置模板 = 六阶段管线 + 附录注入；
     * 自定义模板 = 兜底行为变量替换）。失败原因回填 error（不抛）。
     */
    fun generateUsePrompt() {
        val state = _useState.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val overrides = state.variableValues.filterValues { it.isNotBlank() }
            val activation: TemplateActivation = templateRuntime.activate(
                state.template.id,
                overrides
            )
            // v2.1.0：激活成功即并入模板角色（仅内置模板生效——onTemplateActivatedForRole 校验）。
            // 注意取 state.template（完整模型）：激活快照 TemplateTemplateSnapshot 无 toolRole 字段。
            if (activation.ok && state.template.toolRole.isNotBlank()) {
                onTemplateActivatedForRole(state.template)
            }
            if (!activation.ok) {
                _useState.value = state.copy(
                    error = when (activation.failureReason) {
                        TemplateRuntime.REASON_MISSING_REQUIRED -> languageManager.getString(
                            R.string.template_studio_missing_vars_fmt,
                            activation.missingRequired.joinToString(
                                languageManager.getString(R.string.template_studio_missing_vars_sep)
                            )
                        )
                        else -> languageManager.getString(R.string.template_studio_unavailable)
                    }
                )
                return@launch
            }
            val outcome = templateRuntime.prepareTurn(activation)
            if (!outcome.ok) {
                _useState.value = state.copy(
                    error = languageManager.getString(
                        R.string.template_studio_assemble_failed_fmt,
                        outcome.failure
                            ?: languageManager.getString(R.string.template_studio_unknown_reason)
                    )
                )
                return@launch
            }
            templateRuntime.deactivate(activation)
            // v2.1.0：模板任务收尾不回收角色（专家角色绑定会话而非单次模板任务）
            _useState.value = state.copy(
                generatedPrompt = outcome.request!!.prompt,
                generationNotes = outcome.request!!.enrichmentNotes,
                error = null
            )
        }
    }

    /** 生成结果手递手到 Coding 屏（待发送条；对话框保持打开，用户可继续复制/调整）。 */
    fun sendToCodingScreen() {
        val prompt = _useState.value?.generatedPrompt ?: return
        handoffStore.offer(prompt)
    }

    fun clearMessage() {
        _message.value = null
    }

    /** AgentSettings 快照（Agent 页签的角色分区消费）。 */
    val agentSettings = settingsRepository.agentSettings

    /** 角色变更落回设置仓库（生效链路与聊天顶栏选择器同源）。 */
    fun updateAgentSettings(transform: (com.apex.agent.ui.screen.settings.AgentSettings) ->
        com.apex.agent.ui.screen.settings.AgentSettings) {
        settingsRepository.updateAgentSettings { transform(this) }
    }

    // ═══ v1.9 角色详情（经验卡 + Git 专属技能开关）═══

    /** 打开详情的角色（null = 关闭；用户规格：点击具体 agent 模板查看）。 */
    private val _roleDetail = MutableStateFlow<com.apex.agent.ui.screen.settings.AgentRole?>(null)
    val roleDetail: StateFlow<com.apex.agent.ui.screen.settings.AgentRole?> = _roleDetail.asStateFlow()

    /** 详情角色的经验卡列表（时间序，新在尾；打开详情时后台装载）。 */
    private val _roleDetailExperiences = MutableStateFlow<List<RoleExperience>>(emptyList())
    val roleDetailExperiences: StateFlow<List<RoleExperience>> = _roleDetailExperiences.asStateFlow()

    /** 打开角色详情（IO 装载该角色的经验卷）。 */
    fun openRoleDetail(role: com.apex.agent.ui.screen.settings.AgentRole) {
        _roleDetail.value = role
        viewModelScope.launch(Dispatchers.IO) {
            _roleDetailExperiences.value = roleExperienceStore.list(role.id)
        }
    }

    /** 关闭角色详情。 */
    fun closeRoleDetail() {
        _roleDetail.value = null
        _roleDetailExperiences.value = emptyList()
    }

    /** 删除详情里的一条经验（刷新列表；卷内幂等）。 */
    fun deleteRoleExperience(experienceId: String) {
        val role = _roleDetail.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            roleExperienceStore.delete(role.id, experienceId)
            _roleDetailExperiences.value = roleExperienceStore.list(role.id)
        }
    }

    /** 清空详情角色的经验卷（确认弹层由 UI 自理）。 */
    fun clearRoleExperiences() {
        val role = _roleDetail.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            roleExperienceStore.clear(role.id)
            _roleDetailExperiences.value = emptyList()
            _message.value = languageManager.getString(
                R.string.template_studio_experiences_cleared_fmt, role.name
            )
        }
    }

    /** Git 角色专属技能开关（设置仓库持久化 → 人设通道热重下）。 */
    fun toggleRoleSkill(skillId: String, enabled: Boolean) {
        updateAgentSettings { it.withRoleSkillToggled(skillId, enabled) }
    }
}

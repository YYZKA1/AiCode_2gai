---
name: provider-metadata-injection
description: Inject provider-specific model metadata (cost multipliers, capabilities) into CustomModelMetadataStore for SaaS providers that do not register with models.dev. Use when adding a new SaaS provider's model catalog fields to the AiCode app, or when model rows show no consumption rate or capability tags in the model selection UI. Do not use for standard OpenAI-compatible providers that already have USD prices in models.dev.
---

# Provider Metadata Injection

AiCode 的模型元数据有两条来源：**models.dev 社区快照**（标准 API 供应商有 USD 单价，走 `inputCostUsdPerM`）和 **SaaS 供应商私有 API**（有自己的积分倍率体系，走 `costMultiplier`）。后者必须手动注入到 `CustomModelMetadataStore`，否则模型列表只显示能力标签、看不到消耗速度。

## 架构总览

```
供应商私有 API（如 WorkBuddy /v3/config）
  ↓ parseModelCatalog 升级返回完整 info
ProviderInfo data class（含 creditsMultiplier + 能力字段）
  ↓ 每个 fetchModels 调用链的 upsert 方法
CustomModelMetadataStore（文件: cacheDir/custom-model-metadata.json）
  ↑ ModelMetadataService.resolveAll 自动查 store
mergeModelMetadata 自动合并 → ModelMetadata（costMultiplier / 能力优先取自定义）
  ↓ UI 层（两套 ModelMetadataTags，别漏！）
ProviderModelRow（设置页 ProviderModelComponents.kt）
ModelSelectionRow（聊天弹层 DefaultModelsSection.kt）
```

## 五步接入流程

### 1. 抓原始响应确认字段名

在供应商 `fetchModels` 里先加 debug log dump model row 原始 JSON，**一定要在设备上触发一次 fetch** 拿字段名。典型的倍率字段候选：`credits`（"x0.03 credits"）、`costRate`（0.03）、`consumptionRate`（0.03）、`rate`。能力字段候选：`supportsImages`、`supportsToolCall`、`supportsReasoning`、`temperature`（存在即表示支持自定义温度）、`maxInputTokens`、`maxOutputTokens`。

### 2. 定义 ProviderModelInfo data class

放在供应商专属 models 文件里（例如 `WorkBuddyModels.kt`）。字段从原始响应抓出来什么就加什么，宁可多不可少。`creditsMultiplier` 用 `Double?`——null 表示该模型不参与聊天（视频/图片生成类）。

### 3. 升级 parseModelCatalog

返回类型从 `List<String>` 改为 `List<ProviderModelInfo>`。原始字段解析方式：
- 字符串倍率 → 正则提取数字（`Regex("""x([\d.]+)\s*credits""", IGNORE_CASE)`）
- 布尔能力 → `boolMember("supportsImages")`（null-safe，取不到返回 false）
- reasoning 配置 → 嵌套对象取 `reasoning?.arrayStringMember("supportedEfforts")`

### 4. ModelMetadataService 加入 upsert 方法

签名：`suspend fun upsertXxxModels(providerId: String, infos: List<XxxModelInfo>)`。循环构造 `ModelMetadata` 写入 `customModelMetadataStore.put(providerId, info.id, meta)`。**必须填 `costMultiplier`**——null 时 merge 后 UI 会尝试回退到 models.dev 的 USD 单价；如果两者都没有，该模型行就不显示消耗胶囊。

`mergeModelMetadata` 已经包含 `costMultiplier` / `costMultiplierUnit` 的合并逻辑（自定义优先），upsert 后自动生效。

### 5. 两个 fetch 调用链都加 upsert + resolve

SettingsViewModel 里的两个调用点：
- 登录成功后的 `startWorkBuddyLogin`（或对应供应商登录流程）
- 设置页手动刷新的 `fetchWorkBuddyModels`

模式：
```kotlin
val infos = sessionManager.fetchModels(provider.id, provider.baseUrl)
metadataService.upsertXxxModels(provider.id, infos)
resolveModelMetadata(provider.id, provider.type, infos.map { it.id })
```

## UI 层别忘了两套 ModelMetadataTags

模型标签在**两个文件**里独立维护：
- `ProviderModelComponents.kt` → `ProviderModelRow` → 设置页提供商列表
- `DefaultModelsSection.kt` → `ModelSelectionRow` → 聊天窗口 / 设置页默认模型弹层

两边的 `ModelMetadataTags` 都必须渲染消耗速度胶囊：`metadata.costMultiplier` 优先，null 时回退 `metadata.inputCostUsdPerM`。显示格式：
- `costMultiplier <= 0.005` → `免费`
- `costMultiplier < 1.0` → `x0.03`
- `costMultiplier >= 1.0` → `x1.62`
- USD 单价 → `$5/1M` / `$0.002/1M`

## 验证 checklist

- [ ] 供应商 parseModelCatalog 已升级，返回类型已改
- [ ] ModelMetadata 已加 costMultiplier + costMultiplierUnit（已在 mergeModelMetadata 里合并）
- [ ] upsert 方法已写入 CustomModelMetadataStore
- [ ] 两处 fetch 调用链都先 upsert 再 resolve
- [ ] ProviderModelComponents.kt 的 ModelMetadataTags 渲染了 costMultiplier 胶囊
- [ ] DefaultModelsSection.kt 的 ModelMetadataTags 渲染了 costMultiplier 胶囊（**容易漏**）
- [ ] 编译 BUILD SUCCESSFUL
- [ ] 设备端触发一次 fetch，logcat 确认 upsert 被调用

## 常见陷阱

**两个叫 ModelMetadataTags 的函数分属两个文件**——改完设置页那份必须记得改 DefaultModelsSection.kt 那份。如果聊天窗口看不到消耗胶囊，90% 是漏了这份。

**CustomModelMetadataStore 是文件缓存**——旧版本 fetch 写入的倍率为 null 时，新版本必须重新 fetch 才会覆盖。如果设备上看不到倍率，去设置页手动点一次刷新模型列表。

**models.dev 匹配不到 SaaS 私有模型**——`ModelMetadataService.preferredProviders()` 对 WORKBUDDY 返回空列表，找不到就命中 default()，`inputCostUsdPerM = null`。这是预期行为——SaaS 倍率只能走 CustomModelMetadataStore 注入，不要指望 models.dev。

**reasoning efforts 数组**——WorkBuddy /v3/config 里 reasoning 字段有 `supportedEfforts: ["low","high","max"]` 和顶层 `canDisableThinking` / `defaultEffort`。这些已经进 ModelMetadata 的 reasoning 槽，ReasoningResolver 自动消费。新供应商如果有类似结构请也灌进去。

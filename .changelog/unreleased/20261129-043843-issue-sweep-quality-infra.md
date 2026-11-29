<!-- pr: issue-sweep-quality-infra -->

- #589 死代码清理：10 个 Legacy 工具类约 2800 行删除（#171 四族合并遗留，旧 id 已不下发），工具口径 238→228（About 描述与 README 全景表同步）
- Android Lint 首进 CI（baseline 强制：存量存档、新问题即红）+ 依赖锁定全模块闭环（锁文件 CI 生成入库，解析漂移即红）+ Gradle configuration cache 开启（CI 自证 ~10 分钟纯 configuration 开销）
- Compose 编译器稳定性配置 + 重组报告入 CI 工件（流式模型 stable 兑现，重组问题从此可审计）
- Baseline Profile 三件套：ProfileInstaller + 手写保守启动规则 + reportFullyDrawn TTFD 上报（重启动型应用冷启动 AOT 路径打通）
- CI 供应链加固：static-analysis / modelscope 下载的 Maven jar 全部 sha256 指纹校验（两处清单与官方 .sha1 旁证比对）；版本号外移 gradle.properties 单一事实源（v1.4.8 提取事故根因根治）
- 平台模块补测试：code-workspace 26 项（原子写/坏索引容错/激活恢复/导入只解绑）+ browser-agent 6 项（策略映射/DIFF 渲染），CI 测试矩阵 16→18 项
- plugin-sdk 死契约删除：ApexPluginService 三件套（suspend 形状无法走 AIDL、全仓零引用）

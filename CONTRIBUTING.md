# 贡献指南

感谢参与改进 X_download。提交代码前请确认：

## 分支与提交

- 从 `main` 切出功能分支：`feat/xxx`、`fix/xxx`、`docs/xxx`
- 提交信息遵循 Conventional Commits：
  - `feat: 支持批量粘贴多链接`
  - `fix: 修复视频封面缩略图空白`
  - `docs: 补充构建说明`
- 一个提交只做一件事，避免同一 PR 混入无关重构

## 代码要求

- Kotlin，禁止新增 Java 代码
- 遵循 Kotlin 官方代码风格；命名清晰，避免魔法数字与硬编码文案
- 主线程不做网络/文件/解码；UI 更新必须在主线程
- 新增网络请求必须走 `core/Http`，禁止明文 HTTP
- 涉及 JS 桥的新方法：必须校验入参，并在 `WebBridge` 中集中管理

## 提交前自查

```bash
./gradlew assembleDebug
./gradlew assembleRelease   # 验证 R8 未破坏反射相关逻辑
```

## PR 描述

请说明：改动动机、行为变化、验证方式（截图/日志）、是否影响已有下载记录。

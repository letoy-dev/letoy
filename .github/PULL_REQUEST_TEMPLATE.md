## 改动摘要 / Summary

<!-- 一两句话说明这次 PR 解决了什么问题或新增了什么能力 / Briefly describe what this PR changes and why -->

## 关联 Issue / Related Issue

<!-- 如：Closes #123 -->

## 验证方式 / Verification

- [ ] `cd workerd && node --test tests/*.test.cjs`
- [ ] `./gradlew :app:assembleDebug :app:compileDebugUnitTestKotlin`
- [ ] `./gradlew :app:lintDebug`
- [ ] 真机或模拟器手动验证（请简述机型与场景）/ Manual test on device (if UI/runtime changed)

## 提交前自查 / Checklist

- [ ] 若修改了 `workerd/` 生产文件（不含 `tests/` 和 `README.md`），已递增 `workerd/server.cjs` 中的 `VERSION`
- [ ] 若修改了 App ↔ `workerd` 协议，已同步递增 `PROTO` 并更新 `workerd/README.md`
- [ ] 未提交 `local.properties`、签名密钥、API Key 或其他敏感信息
- [ ] 新增面向用户的界面文案已补齐中英文资源（`values/strings.xml` 与 `values-zh/strings.xml`）

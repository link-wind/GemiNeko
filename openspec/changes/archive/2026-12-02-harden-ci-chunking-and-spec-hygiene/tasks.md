## 1. 前端按需拆包与 HLS 懒加载

- [x] 1.1 修改 `web/src/components/Player.tsx`，将 `hls.js` 改为仅在 `kind === 'hls'` 时动态 `import('hls.js')`，并处理快速切集与组件卸载时的取消清理及非 MSE 原生回退
- [x] 1.2 修改 `web/vite.config.ts`，配置 `rollupOptions.output.manualChunks` 拆分 `vendor-react`、`vendor-motion`、`vendor-ui`、`vendor-hls` 与 `vendor-anime4k`，验证 `npm --prefix web run build` 产物大小与首屏依赖图

## 2. CI 自动门禁与规范清零

- [x] 2.1 新建 `.github/workflows/ci.yml`，配置 `backend-unit`、`backend-reliability-it`、`python-tests`、`web-build`、`openspec-validate` 五个门禁任务并验证 YAML 语法
- [x] 2.2 更新 `openspec/specs/external-animations/spec.md` 与 `openspec/specs/web-ui/spec.md` 的 `Purpose` 描述，并在合并 delta 后执行 `openspec validate --all --strict --no-interactive` 确认 13/13 零警告通过

## 3. 文档同步与本地全量验证

- [x] 3.1 在 `docs/DESIGN.md` 第 25 节按日期追加 `25.6`（邮箱验证码注册、品牌与 SEO/GEO、实时超清及 CI/前端拆包口径），同步更新 `README.md` 里程碑表与实测命令说明
- [x] 3.2 在本机运行与 CI 等效的后端测试、Python 单测、前端构建及 OpenSpec 全量严格校验，将实测结果与已知限制写入 `docs/validation/harden-ci-chunking-and-spec-hygiene.md` 并完成归档

# 本地服务器自动部署与更新指南（GHCR 镜像拉模式）

本方案面向 **局域网 / 家庭服务器 / NAS / 本机 Docker**，无需把 SSH 暴露到公网，也无需在服务器上安装 Maven/Node 编译代码：

```text
提 PR ─▶ GitHub CI（5 项全绿）─▶ 合并至 main ─▶ GitHub Actions 自动构建并推送 GHCR 镜像
                                                            │
本地服务器定时任务（每 5 分钟）◀──── 拉取检测新镜像 ─────────┘
        │
        ├─ 无变化 ─▶ 静默退出（零重启）
        └─ 有更新 ─▶ Flyway 迁移（失败即中止）─▶ 无缝更新 api / worker / web ─▶ 健康检查
```

---

## 一、GitHub 侧一次性准备

1. **确认 Actions 自动推送镜像**：
   - 工作流位于 [.github/workflows/release-images.yml](../.github/workflows/release-images.yml)。
   - 仅当 `main` 分支的 `CI` 全部 5 项通过、打 `v*` 标签或手动点击 **Actions → Release Images (GHCR) → Run workflow** 时才会构建并推送镜像。
   - 默认构建 `linux/amd64`；如果你的本地服务器是 **ARM64**（如 Mac mini / 树莓派 / ARM NAS），可在手动触发时填 `platforms=linux/arm64`，或将工作流默认值改为 `linux/arm64`。
2. **拉取镜像凭据（仅私有仓库需要）**：
   - 若仓库/Packages 为公开，可跳过登录；
   - 若为私有，在 GitHub 生成仅含 `read:packages` 权限的 Personal Access Token，在本地服务器登录一次：
     ```bash
     echo "<你的_READ_PACKAGES_TOKEN>" | docker login ghcr.io -u <你的GitHub用户名> --password-stdin
     ```

---

## 二、本地服务器首次部署

1. 在本地服务器克隆仓库并准备 `.env`（密钥只放本地 `.env`，绝不提交到 Git）：
   ```bash
   git clone git@github.com:link-wind/GemiNeko.git mangashelf
   cd mangashelf
   cat > .env <<'EOF'
   # 镜像仓库前缀（小写，对应 GitHub 仓库 owner/repo）
   GHCR_IMAGE_PREFIX=link-wind/gemineko
   IMAGE_TAG=latest

   # 必填：生产管理员密码（至少 12 位）
   MANGASHELF_ADMIN_PASSWORD=请替换为强密码

   # 可选：数据库/对象存储凭据
   POSTGRES_PASSWORD=请替换为强密码
   S3_SECRET_KEY=请替换为强密码

   # 可选：影视专区 TMDB 与代理配置
   MANGASHELF_TMDB_API_KEY=
   MANGASHELF_TMDB_PROXY=
   MANGASHELF_DOUBAN_PROXY=
   MANGASHELF_BANGUMI_PROXY=
   EOF
   ```
2. 准备语义检索模型文件（可选，如不需要向量搜索可忽略）：将 `multilingual-e5-small.onnx` 与词表放至 `./server/models/`。
3. 首次启动（自动拉镜像、建库迁移并拉起全套服务）：
   ```bash
   chmod +x deploy/update-local.sh
   FORCE_UPDATE=1 ./deploy/update-local.sh
   ```
   服务就绪后，前端与 API 同源暴露在 `http://127.0.0.1:8080`（由宿主机 Nginx / Caddy / Cloudflare Tunnel 接入域名与 HTTPS）。

---

## 三、开启定时自动更新（每 5 分钟检查）

在本地服务器执行 `crontab -e`，加入一行（路径改为你服务器的实际仓库目录）：

```cron
*/5 * * * * /path/to/mangashelf/deploy/update-local.sh >> /var/log/mangashelf-update.log 2>&1
```

> 脚本按提交号检查三份镜像的一致性。发布不完整时停止本轮更新，版本相同时跳过重启。虚拟机可使用 deploy/compose.windows-vm.local 保留自己的端口和域名设置。首次接入前需核对已有数据库的 Flyway 记录，并将服务器目录里的 Compose 配置和模型文件更新到对应版本。

---

## 四、一键回滚到历史版本

每次发布都会同时打上 `sha-<7位提交哈希>` 标签（可在 GitHub Packages 页面查看）。若某个版本有问题，先核对数据库结构是否兼容，再指定旧哈希回滚应用镜像：

```bash
IMAGE_TAG=sha-34ab273 ./deploy/update-local.sh
```

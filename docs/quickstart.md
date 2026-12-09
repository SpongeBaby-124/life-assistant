# 全民快速部署指南（含无域名 / IP 替代方案）

本指南帮助你在 **15 分钟内**完成 Life Assistant 单人自托管部署，并把手机 App 成功配对上线。

---

## 一、先选你的网络接入路线（4 档全覆盖）

Android 采集端默认要求 **HTTPS** 保护你的设备 Token 和生活隐私。按你的服务器条件对号入座：

| 路线 | 适用环境 | 是否需要买域名 | 安全性 | 推荐指数 |
| :--- | :--- | :---: | :--- | :---: |
| **路线 1：`sslip.io` + Caddy** | 海外 VPS（80/443 端口开放） | ❌ 不需要 | ⭐⭐⭐⭐⭐ 真 HTTPS（Let's Encrypt） | ⭐⭐⭐⭐⭐ |
| **路线 2：Tailscale Funnel / 私网** | 国内未备案 VPS、家里旧电脑、树莓派、NAS（无公网 IP 也能用） | ❌ 不需要 | ⭐⭐⭐⭐⭐ 真 HTTPS 或 WireGuard 加密私网 | ⭐⭐⭐⭐⭐ |
| **路线 3：Cloudflare Tunnel** | 国内未备案 VPS，追求零入站端口暴露与稳定直连 | 需便宜域名（如 `.xyz`/`.shop`） | ⭐⭐⭐⭐⭐ 真 HTTPS + 零公网端口 | ⭐⭐⭐⭐ |
| **路线 4：裸 IP + 自定义端口直连** | 局域网测试，或实在不想配 HTTPS 的兜底直连 | ❌ 不需要 | ⚠️ 局域网安全；**公网明文有泄露风险** | ⭐⭐（仅兜底） |

---

## 二、第 1 步：初始化单人配置

在服务器上拉取代码并运行向导（需要 Python 3.10+ 与 PyYAML，若无 PyYAML 可 `pip install pyyaml` 或直接使用 Docker）：

```bash
git clone https://github.com/SpongeBaby-124/life-assistant.git
cd life-assistant
python3 scripts/init_setup.py
```

向导会自动完成：
1. 生成高熵随机设备令牌 `dt_...` 并以 `0600` 权限写入 `deploy/data/config/devices.yaml`；
2. 生成单人默认规则 `deploy/data/config/tenant-default-rules.yaml` 与 `tenants.yaml`；
3. 生成可选跨机 Agent 密钥 `LA_AGENT_API_KEY`（`ak_...`）与 `deploy/.env`；
4. 在终端输出一行可直接粘贴进手机 App 的配对 JSON。

---

## 三、第 2 步：启动服务端（任选一种路线）

### 路线 1：海外 VPS 无域名自动 HTTPS（最省心）

假设你的服务器公网 IP 是 `203.0.113.10`，把点换成横杠就是免费魔法域名 `203-0-113-10.sslip.io`（无需注册任何账号）。

```bash
# 确保防火墙已放行 TCP 80 和 443
cd deploy
# 编辑 .env，设置 LA_DOMAIN=203-0-113-10.sslip.io
docker compose --profile caddy up -d --build
```

等待约 30 秒，验证自动签发的 HTTPS 证书生效：
```bash
curl -fsS https://203-0-113-10.sslip.io/healthz
```

### 路线 2：Tailscale（国内未备案 / 无公网 IP / 家庭主机首选）

1. 在服务器启动网关（仅监听本机回环）：
   ```bash
   cd deploy
   docker compose up -d --build
   ```
2. **方式 2a（手机免装任何软件）**：在服务器开启 Tailscale Funnel，直接白嫖官方受信任 `*.ts.net` HTTPS 地址：
   ```bash
   tailscale funnel 8000
   ```
   终端会输出类似 `https://my-server.tail1234.ts.net`，直接填入手机 App 即可！
3. **方式 2b（手机同登 Tailscale 私网直连）**：
   修改 `deploy/.env` 令 `LA_LISTEN_HOST=<你的Tailscale内网100.x IP>`，重启容器；手机端 App 开启「允许非 HTTPS（IP / 局域网 / Tailscale 直连）」并填 `http://100.x.y.z:8000`（底层走 WireGuard 加密私网，不会在公网明文暴露）。

### 路线 3：国内未备案 VPS + Cloudflare Tunnel

1. 在 Cloudflare Zero Trust 后台创建一个 Tunnel，将你的子域名（如 `la.yourdomain.com`）指向 `http://gateway:8000`，复制生成的 Tunnel Token；
2. 填入 `deploy/.env` 中的 `CF_TUNNEL_TOKEN=`；
3. 启动：
   ```bash
   cd deploy
   docker compose --profile tunnel up -d --build
   ```

### 路线 4：裸 IP + 非标端口兜底直连（局域网或自担风险测试）

1. 在 `deploy/.env` 中设置：
   ```env
   LA_LISTEN_HOST=0.0.0.0
   LA_PORT=18000
   ```
2. 服务器防火墙放行 TCP `18000`，执行 `cd deploy && docker compose up -d --build`；
3. 在手机 App 设置页开启 **「允许非 HTTPS（IP / 局域网 / Tailscale 直连）」**，填入 `http://<服务器IP>:18000` 并确认安全提示。
   > **强提醒**：若为公网 IP 明文 HTTP，设备 Token 和通知原文可被中间网络截获；验证跑通后强烈建议切换至路线 1/2/3。

### 备选：不使用 Docker 的原生轻量 Systemd 部署（2C2G 小内存服务器友好）

```bash
python3 -m venv /opt/life-assistant/venv
/opt/life-assistant/venv/bin/pip install -r server/requirements.txt
cp -r server/* /opt/life-assistant/
printf '#!/usr/bin/env bash\nexec /opt/life-assistant/venv/bin/python /opt/life-assistant/cli/la_cli.py "$@"\n' > /usr/local/bin/la-cli
chmod +x /usr/local/bin/la-cli
cp deploy/systemd/life-assistant.service.template /etc/systemd/system/life-assistant.service
systemctl daemon-reload && systemctl enable --now life-assistant
```

---

## 四、第 3 步：手机端 URL 与 Key 分发配对

### 方式 A：单行配对 JSON（最快）
直接复制 `init_setup.py` 输出的 JSON（或随时运行以下命令重新导出）：
```bash
# Docker 部署：
docker exec life-assistant-gateway la-cli pair --url https://你的地址
# 原生部署：
la-cli pair --url https://你的地址
```
把这行 JSON 发送到手机剪贴板 → 打开 App → 右上角「设置」→ 点 **「粘贴配置 JSON 或配对链接导入」** → 自动保存、测试并拉取白名单。

### 方式 B：一次性阅后即焚配对链接（不在聊天记录留明文 Token）
在启用了 `LA_AGENT_API_KEY` 的环境下运行：
```bash
LA_AGENT_API_KEY=<你的Key> la-cli pair --url https://你的地址 --gateway http://127.0.0.1:8000 --ttl 300
```
命令会生成一个 **5 分钟有效、读取一次立刻销毁**的 `https://你的地址/v1/pair/<随机短码>` 链接。手机复制该链接点「粘贴配置 JSON 或配对链接导入」即可完成配对，且链接立刻失效。

### 设备令牌轮换与吊销
- 查看已注册设备（自动脱敏）：`la-cli device list`
- 新增备用机或平板（`shared` 隐私模式）：`la-cli device add my-pad --mode shared --url https://你的地址`
- 怀疑泄露一键换密（无需重启服务）：`la-cli device rotate my-phone --url https://你的地址`
- 立即吊销丢失设备：`la-cli device revoke my-phone`

---

## 五、可选功能开关

- **开启实验性小米运动健康同步**（默认关闭）：在 `deploy/.env` 设置 `LA_MI_HEALTH_ENABLED=1` 并重启网关，App 拉取一次配置后「设置」页会自动出现手环同步入口。启用前请阅读 [SECURITY.md](../SECURITY.md) 免责声明。
- **自定义助手称呼**：修改 `config/tenant-default-rules.yaml` 中的 `assistant_name` 并把 `version` 加 1，App 同步配置后即刻生效。

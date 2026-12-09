# Agent 兼容与对接手册（Hermes / OpenClaw / HTTP API / Webhook）

Life Assistant 将**采集与规则网关**和 **AI Agent 大脑**彻底解耦，你可以按自己的技术栈自由接入：

---

## 一、最快接入方式：直接让你的 Agent 自己接通（推荐）

无论你用的是 **Hermes Agent**、**OpenClaw** 还是其他支持工具与定时任务的 Agent，都不需要手工死抠每一条配置：

1. 打开 [prompts/AGENT_INTEGRATION_PROMPT.md](../prompts/AGENT_INTEGRATION_PROMPT.md)；
2. 填写顶部的 3~5 行连接参数（本机 `la-cli` 或 远程 HTTP `URL + LA_AGENT_API_KEY`、推送目标、城市经纬度）；
3. 整段复制发给你的 Agent。它会自动调用 `doctor` 探测环境、按自身平台能力选择最优对接路径、写入安全红线并跑通 5 项端到端验收。

---

## 二、同机 Hermes Agent 原生一键对接

当 Life Assistant 网关与 `NousResearch/hermes-agent`（已验证 `v0.23.5+`）跑在同一台 Linux 主机上时，可享受**零内存开销秒级原子唤醒**：

1. 在 `deploy/.env` 或 `/etc/life-assistant/env` 中启用原子唤醒：
   ```env
   LA_TRIGGER_BACKEND=hermes_jobs_lock
   LA_HERMES_HOME=/root/.hermes
   LA_DISPATCHER_ENABLED=1
   ```
   > 如网关运行在 Docker 内，请取消 `deploy/docker-compose.yml` 中 `volumes` 下 `~/.hermes/cron:/hermes-cron` 的注释。
2. 运行全量声明式安装器（幂等，从零建齐全部 8 类任务 + 动态渲染 `SKILL.md`）：
   ```bash
   python3 hermes/install.py --data-root /data/life-assistant
   bash hermes/verify_stack.sh
   ```
3. 如你遇到不同版本 Hermes 导致 `jobs.json` 字段格式变化，可随时切换为 `prompts/AGENT_INTEGRATION_PROMPT.md` 让 Hermes 用其原生 `cronjob` 工具兼容接入。

---

## 三、跨机 / Docker / OpenClaw 对接（`/v1/agent/*` HTTP API + Webhook）

当你的 Agent（如本地电脑上的 OpenClaw、云端独立容器、n8n、Dify 或自建机器人）与 Life Assistant 服务端不在同一台主机时：

### 1. 开启 Agent HTTP API
在服务端环境变量配置独立的高熵密钥 `LA_AGENT_API_KEY`（**切勿与手机设备 Token 混用**；未设置时整组 `/v1/agent/*` 返回 404）：
- **安全边界**：`deploy/caddy/Caddyfile` 与 `nginx-life-assistant.conf` 默认拦截公网访问 `/v1/agent/*`。建议仅通过本机回环、局域网或 Tailscale 私网调用此组接口。

| 方法与路径 | 说明 |
| :--- | :--- |
| `GET /v1/agent/doctor` | 输出服务健康度、配置项与能力清单 |
| `GET /v1/agent/brief?type=morning\|evening\|weekly\|pulse` | 拉取脱敏晨报 / 晚报 / 周复盘 / 思考脉搏 JSON |
| `GET /v1/agent/alerts` | 运行零 Token 规则巡检并返回需提醒文本 |
| `GET /v1/agent/inbox?stable=true` | 读取待处理的拍照速记与白名单通知（无工作返回 `{"idle": true}`） |
| `POST /v1/agent/inbox/{event_id}/mark` | 回标通知状态 `{"status": "processed" \| "ignored"}` |
| `GET /v1/agent/photos/{photo_id}` | 下载去 EXIF 后的拍照速记图片供多模态模型识别 |
| `POST /v1/agent/photos/{photo_id}/status` | 更新照片状态 `{"status": "confirming" \| "done" \| "failed", "count": 2}` |
| `GET /v1/agent/followups/due?mode=direct\|think` | 认领此刻到期的自主便利贴 |
| `POST /v1/agent/command` | 白名单受限命令网关，Body 为 `{"argv": ["todo", "list"]}` |

### 2. 开启实时 Webhook 秒级唤醒（OpenClaw / n8n / 自建 Bot）
在服务端环境变量设置：
```env
LA_TRIGGER_BACKEND=webhook
LA_WEBHOOK_URL=https://your-agent-or-n8n.example/webhook/life-assistant
LA_WEBHOOK_SECRET=your-hmac-secret
```

当收到拍照速记、外卖放柜/取餐码、快递取件码或自主便利贴到点时，服务端立即 POST 标准 JSON：
```json
{
  "event": "inbox.urgent",
  "kind": "urgent_inbox",
  "tenant": "default",
  "timestamp": "2026-12-09T20:45:00+08:00",
  "summary_hint": "收到高时效履约通知（取件码/外卖送达/行程变更）",
  "pull_command": "la-cli inbox list --stable",
  "pull_endpoint": "/v1/agent/inbox"
}
```
若配置了 `LA_WEBHOOK_SECRET`，请求头会附带 `X-LA-Signature: sha256=<hmac_hex>` 供接收端验签防伪造。

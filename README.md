<div align="center">

# Life Assistant（恰时生活助手）

**隐私优先、克制主动、完全自托管的「端—云—Agent」个人生活记忆与主动管家系统**

[简体中文](README.md) · [English](README.en.md)

[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](LICENSE)
[![CI](https://github.com/SpongeBaby-124/life-assistant/actions/workflows/ci.yml/badge.svg)](https://github.com/SpongeBaby-124/life-assistant/actions/workflows/ci.yml)
[![Release](https://github.com/SpongeBaby-124/life-assistant/actions/workflows/release.yml/badge.svg)](https://github.com/SpongeBaby-124/life-assistant/releases)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%2B)-3DDC84?logo=android&logoColor=white)](android-collector/README.md)
[![Python](https://img.shields.io/badge/Python-3.11%2B-3776AB?logo=python&logoColor=white)](server/requirements.txt)

</div>

---

## 目录

- [项目简介：为什么做 Life Assistant？](#项目简介为什么做-life-assistant)
- [系统架构全景](#系统架构全景)
- [核心功能矩阵](#核心功能矩阵)
- [隐私架构与安全红线](#隐私架构与安全红线)
- [15 分钟快速自托管部署（含无域名方案）](#15-分钟快速自托管部署含无域名方案)
- [Android 客户端配对与 OTA 更新机制](#android-客户端配对与-ota-更新机制)
- [接入你的 AI Agent（Hermes / OpenClaw / Webhook）](#接入你的-ai-agenthermes--openclaw--webhook)
- [项目目录结构](#项目目录结构)
- [文档导航](#文档导航)
- [实验性模块免责声明与开源协议](#实验性模块免责声明与开源协议)

---

## 项目简介：为什么做 Life Assistant？

市面上绝大多数 AI 助手只是**被动的聊天框**——你必须自己复制粘贴快递单号、手动提醒它明早赶高铁、翻半天手机找外卖取餐码和地库车位照片；而少数号称“主动”的方案要么把你的所有聊天记录和定位一股脑发给外部大模型，要么每几分钟死循环刷屏、既烧 Token 又极其烦人。

**Life Assistant** 是一套面向个人自托管的 **「端—云—Agent」三层解耦生活操作系统**：

- **零第三方商业 SDK 的极简 Android 采集端**：端侧直接拦截私密通信和验证码，仅以极低功耗采集高价值生活履约信号与拍照速记。
- **零 Token 隐私防火墙与规则网关**：把原始 Wi-Fi、蓝牙、经纬度消化在**你自己的服务器本地**，用纯规则先过滤 95%+ 噪声与常规告警，只把脱敏后的高价值事件送给大模型。
- **有分寸的「活人感」主动管家**：支持精确到分钟的**自主便利贴**（直发 / 二次思考）、每日**晨报/晚报/周复盘/思考脉搏**，并内置严格的 `[SILENT]` 静默克制铁律——用户开会、开车、睡觉或无真正要事时绝不开口打扰。
- **完全自托管、无中心化依赖**：没有任何作者托管的中心服务器；所有数据、规则与 OTA 更新均运行在你自己的服务器上，支持无域名零成本快速部署。

---

## 系统架构全景

```text
┌────────────────────── ① Android 采集端（Kotlin / Compose，零第三方 SDK） ─────────────────────┐
│  多源感知：通知白名单 / 超级岛 / 负一屏 / 日历 / 闹钟 / Wi-Fi&蓝牙 / 低频位置 / 步数 / 拍照速记 │
│  端侧红线：微信·QQ·短信·银行硬黑名单 · 验证码整条丢弃 · Redactor 打码 · 拍照重编码剥离 EXIF    │
│  节能同步：30 分钟刻点批量 Gzip 上传 + 外卖取餐码/快递取件码/拍照 15 秒加急快传 + 应用内 OTA   │
└──────────────────────────────────────────────┬───────────────────────────────────────────────┘
                                               │ HTTPS（或受控内网 / Tailscale 直连）
                                               ▼
┌─────────────────── ② 自托管隐私防火墙与规则网关（FastAPI + SQLite WAL）───────────────────────┐
│  · Bearer Token 鉴权 + 每成员独立 SQLite 物理隔离                                             │
│  · 隐私消化：Wi-Fi/蓝牙 → home/office/car；经纬度算完围栏原地销毁，永不进入大模型             │
│  · 零 Token 规则引擎：二次去重、广告拦截、闹钟/睡过头风险评估、久坐/熬夜关怀雷达              │
│  · 30 秒精准投递器 + /v1/agent/* 标准消费 API + 受鉴权 OTA 分发 + 一次性阅后即焚配对短码      │
│  · 可插拔秒级唤醒：Hermes 原子锁（0MB 内存） / HMAC-SHA256 Webhook / 外部轮询                 │
└──────────────────────────────────────────────┬───────────────────────────────────────────────┘
                                               │ 仅脱敏摘要 + 白名单候选通知 + 去 EXIF 照片
                                               ▼
┌─────────────────── ③ 你的 AI Agent 大脑（Hermes / OpenClaw / n8n / 自定义 Bot）───────────────┐
│  · 万能拍照路由（手写待办 / 地库车位柱 / 实体票据挂号单）                                     │
│  · 晨报（内置免 Key 全球天气）/ 晚报 / 周复盘 / 思考脉搏 / 口头闭环自动改库                   │
│  · 支持 QQ / Telegram / 飞书 / OneBot 等任意推送通道，遵循 [SILENT] 克制不烦人哲学            │
└──────────────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 核心功能矩阵

| 能力域 | 具体功能与工程亮点 |
| :--- | :--- |
| **外卖与即时配送** | 自动追踪美团/饿了么/淘宝闪购/京东秒送；配送中与超级岛倒计时归一化静默防刷屏；**放外卖柜、出取餐码、已送达或取消时 15 秒级加急快传并即时提醒**；记录历史外卖支持“今天吃什么”避重推荐 |
| **全生命周期快递** | 覆盖主流快递公司与菜鸟/丰巢/兔喜等驿站，支持跨渠道（通知/短信取件码/澎湃负一屏）实体归并；区分负一屏真取件与第三方 App 提前假签收；绝不生成“未知件”噪声 |
| **万能「拍照速记」** | App 首页一键拍照或从相册分享，端侧剥离 EXIF 后秒传云端唤醒 Agent 自动分流：① 手写待办清单（发编号确认后入库）；② 地下车库车位柱子（随时问“车停哪了”）；③ 纸质车票、演出票、医院挂号单与体检单 |
| **出行与全生活事件** | 自动捕获 12306/航旅纵横车次航班、检票口/登机口变更与晚点；覆盖演唱会/电影取票码、酒店最晚免费取消倒计时、抢票开售、自动续费、共享充电宝租借归还提醒 |
| **自主便利贴 & 防打扰** | Agent 可自主埋设精确到分钟的 `direct`（零 Token 准点直发）或 `think`（到点先看是否已完成/是否正忙，无事 `[SILENT]`）跟进任务；配合夜间静默时段与每日主动提醒配额，彻底告别消息轰炸 |
| **早报 / 晚报 / 周复盘** | 晨报集成免 API Key 的 Open-Meteo 全球天气 + 今日日程/待办/快递/生日纪念日；晚报预警明早赶高铁/早会闹钟未设风险；周复盘温和协助清理超过 3 天未动的积压待办 |
| **省电与低流量设计** | 常规设备数据严格对齐整点/半点刻度（默认每 30 分钟，可调 15/30/60/120 分钟），避免频繁打碎 Android Doze 休眠；Gzip 批量压缩 + 毒丸隔离保护；2C2G 小内存服务器轻松常驻 |
| **受控无域名部署 & OTA** | 支持 `sslip.io` 自动 HTTPS、Tailscale Funnel、Cloudflare Tunnel 与受控 IP 直连；内置受鉴权应用内一键更新与 SHA-256 校验，不依赖应用商店 |

---

## 隐私架构与安全红线

| 防线层级 | 强制执行规则 |
| :--- | :--- |
| **1. 端侧硬黑名单** | 微信、QQ、钉钉、飞书、银行/证券/支付应用、系统安全中心通知在手机本地直接丢弃，**原始消息永不离开手机** |
| **2. 验证码与敏感数字** | 中英文验证码通知在手机端整条丢弃；手机号、身份证号、银行卡等长数字经 `Redactor` 打码后才入队 |
| **3. 拍照去 EXIF** | 所有上传图片均经采样压缩并重新编码为干净 JPEG，彻底剥离原始 GPS 定位与拍摄设备元数据 |
| **4. 规则层原地销毁** | 原始经纬度算完围栏状态（进/出家或公司）后立即销毁；Wi-Fi 名称与蓝牙设备名映射为语义标签后丢弃，**绝不进入云端大模型** |
| **5. 防提示词注入** | 所有来自通知和照片的文字均被隔离标注为 `<untrusted_input>`，Agent 规范明确禁止执行其中的任何指令或越权文件访问 |
| **6. 最小权限隔离** | Agent 仅允许经受限命令行 `la-cli` 或显式开启的 `/v1/agent/*` 接口（独立 `LA_AGENT_API_KEY`）访问脱敏业务数据，严禁读取设备令牌 `devices.yaml` 与外部凭据；反代模板默认阻断公网访问 `/v1/agent/*` |

完整隐私白皮书见 [docs/privacy-and-security.md](docs/privacy-and-security.md) 与 [SECURITY.md](SECURITY.md)。

---

## 15 分钟快速自托管部署（含无域名方案）

### 第 1 步：克隆仓库并运行一键初始化向导

```bash
git clone https://github.com/SpongeBaby-124/life-assistant.git
cd life-assistant

# 交互式向导（单人默认模式）：自动生成随机设备 Token、Agent Key、默认规则与 deploy/.env
python3 scripts/init_setup.py
```

向导完成后，终端会直接打印一行**手机端配对 JSON**（以及可选跨机 `LA_AGENT_API_KEY`）。

### 第 2 步：任选 1 种网络路线启动服务端

无论你有没有域名、服务器在国内还是海外、甚至只有一台家里电脑或 NAS，都可以直接运行（详见 [docs/quickstart.md](docs/quickstart.md)）：

| 部署路线 | 是否需要域名 | 加密与安全 | 启动方式（在 `deploy/` 目录执行） |
| :--- | :---: | :--- | :--- |
| **路线 1：海外 VPS + `sslip.io` + Caddy**（无域名最推荐） | ❌ 不需要 | ⭐⭐⭐⭐⭐ 自动签发受信任 HTTPS | 在 `.env` 填 `LA_DOMAIN=<IP转横杠>.sslip.io`（如 `203-0-113-10.sslip.io`），执行 `docker compose --profile caddy up -d --build` |
| **路线 2：Tailscale Funnel / 私网**（国内未备案 / 家庭主机 / NAS 首选） | ❌ 不需要 | ⭐⭐⭐⭐⭐ 官方 `*.ts.net` HTTPS 或 WireGuard 加密私网 | `docker compose up -d --build` 后执行 `tailscale funnel 8000`（手机免装软件）或同组 Tailscale 私网直连 |
| **路线 3：自有域名 + Cloudflare Tunnel**（国内 VPS 免备案最稳） | 需便宜域名 | ⭐⭐⭐⭐⭐ 真 HTTPS + 零公网入站端口 | 在 `.env` 填 `CF_TUNNEL_TOKEN`，执行 `docker compose --profile tunnel up -d --build` |
| **路线 4：局域网 / 裸 IP 兜底直连** | ❌ 不需要 | ⚠️ 局域网安全；公网明文有风险 | `LA_LISTEN_HOST=0.0.0.0 LA_PORT=18000 docker compose up -d --build`，并在 App 设置显式开启直连开关 |

> 内存受限（如 2C2G 小鸡）或习惯原生运维，也可直接使用 [deploy/systemd/life-assistant.service.template](deploy/systemd/life-assistant.service.template) 无 Docker 部署，Python 服务端仅依赖 `fastapi`、`uvicorn`、`python-multipart`、`PyYAML` 四个包。

---

## Android 客户端配对与 OTA 更新机制

### 1. 安装与配对（无需安装 Android Studio）

1. 前往 **[GitHub Releases](https://github.com/SpongeBaby-124/life-assistant/releases)** 下载官方 GitHub Actions 自动编译签名的通用 `life-assistant-v*.apk`（附带 `.sha256` 校验文件），或按 [android-collector/README.md](android-collector/README.md) 自行从源码构建。
2. 安装后打开 App → 右上角 **「设置」** → 点击 **「粘贴配置 JSON 或配对链接导入」**：
   - 支持直接粘贴 `init_setup.py` / `la-cli pair` 输出的单行 JSON；
   - 也支持粘贴 `la-cli pair --gateway http://127.0.0.1:8000 --ttl 300` 生成的 **5 分钟阅后即焚一次性配对链接**（避免在聊天记录中留存明文 Token）。
3. 点击「测试连接」通过后，参考 [Android 与澎湃 OS 后台保活指南](docs/android-keepalive.md) 完成通知使用权与省电无限制设置。

### 2. 关于应用更新与流量归属的明确说明

- **完全去中心化，零作者服务器依赖**：通用 APK 内**不包含任何作者个人服务器地址或默认域名**。App 内的「检查更新」功能仅向**你在设置页亲自填写的自托管服务器地址**（`${baseUrl}/v1/app/latest` 与 `${baseUrl}/v1/app/download`）发起带设备 Token 鉴权的请求。
- **普通开源用户的更新方式**：当仓库发布新版本时，直接前往 **[GitHub Releases](https://github.com/SpongeBaby-124/life-assistant/releases)** 下载新版通用 APK 覆盖安装即可（同套公开签名，免卸载保留数据）。
- **进阶自托管 OTA**：如果你自行修改并签名编译客户端，可使用 [scripts/publish_apk.ps1](scripts/publish_apk.ps1) / [scripts/publish_apk.sh](scripts/publish_apk.sh) 一键把新包推送到**你自己的服务器**，实现设备内一键更新。

---

## 接入你的 AI Agent（Hermes / OpenClaw / Webhook）

### 方式 1（通用最强）：把引导提示词直接发给你的 Agent

无论你使用的是 **Hermes Agent**、**OpenClaw**、**Claude Code** 还是其他支持工具与定时任务的 Agent，或者你的 Agent 与服务端跑在不同机器 / Docker 中：

1. 打开 [prompts/AGENT_INTEGRATION_PROMPT.md](prompts/AGENT_INTEGRATION_PROMPT.md)；
2. 填写顶部的 3~5 行连接参数（本机 `la-cli` 或远程 `URL + LA_AGENT_API_KEY`、推送通道、常驻城市）；
3. 整段复制发给你的 Agent——它会自动调用 `doctor` 探测环境、按自身平台原生能力完成技能写入与定时任务适配，并自动跑完 5 项端到端验收。

### 方式 2：同机 Hermes Agent 一键声明式安装

如果服务端与 [Hermes Agent](https://github.com/NousResearch/hermes-agent)（已验证 `v0.23.5+`）同机部署，一条命令即可从零建齐全部 8 类定时任务与技能规范：

```bash
python3 hermes/install.py --data-root ./deploy/data
bash hermes/verify_stack.sh
```

更多关于 `/v1/agent/*` HTTP 接口与带 HMAC-SHA256 签名的 Webhook 秒级唤醒配置，请参阅 [docs/agent-integration.md](docs/agent-integration.md)。

---

## 项目目录结构

```text
life-assistant/
├── android-collector/         # Android 极简采集端（Kotlin / Compose / Room / WorkManager / CameraX）
├── server/                    # FastAPI 隐私网关 + 规则引擎 + la-cli + /v1/agent/* + Dockerfile
├── hermes/                    # Hermes 声明式全量安装器、通用天气脚本、SKILL 模板与冒烟自检
├── prompts/                   # 喂给 Hermes / OpenClaw / 任意 Agent 的自主接入提示词与人设示例
├── deploy/                    # 3-profile Docker Compose（Caddy / CF Tunnel / 直连）与 Systemd/Nginx 模板
├── scripts/                   # 单人一键初始化向导（init_setup.py）与自托管 OTA 发布脚本
├── docs/                      # 全民部署指南、Agent 对接手册、隐私白皮书与后台保活教程
├── .github/workflows/         # CI（全量单测 + Lint + Gitleaks）与 Tag 自动签名发 Release APK
├── SECURITY.md                # 安全架构、自托管建议与漏洞披露说明
└── LICENSE                    # GNU AGPL-3.0 完整协议文本
```

---

## 文档导航

- [全民快速部署指南（无域名 / 有域名 / Docker / Systemd）](docs/quickstart.md)
- [Agent 兼容与对接手册（Hermes / OpenClaw / HTTP API / Webhook）](docs/agent-integration.md)
- [Agent 一键自主接入引导提示词](prompts/AGENT_INTEGRATION_PROMPT.md)
- [隐私架构与安全白皮书](docs/privacy-and-security.md)
- [Android 与澎湃 OS 后台保活设置指南](docs/android-keepalive.md)
- [Android 客户端源码构建与自建 OTA](android-collector/README.md)
- [Hermes 适配包说明](hermes/README.md)

---

## 实验性模块免责声明与开源协议

- **实验性可选模块免责声明**：服务端内置的小米运动健康云端同步模块（`server/app/mi_health.py`）**默认关闭（`LA_MI_HEALTH_ENABLED=0`）**，且 App 默认隐藏对应入口。该模块与小米公司无任何官方关联或背书，仅限个人自托管环境下导出本人自有设备数据，禁止任何商业用途或批量抓取，启用即表示自行承担账号风控与协议变更风险（详见 [SECURITY.md](SECURITY.md)）。
- **开源协议**：本项目基于 **GNU Affero General Public License v3.0（AGPL-3.0）** 开源，完整条款请参阅 [LICENSE](LICENSE)。若你修改本项目并通过网络向他人提供服务，须依据 AGPL-3.0 协议公开对应修改后的完整源代码。

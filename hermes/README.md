# Hermes Agent 适配与声明式部署包

本目录用于将 Life Assistant 一键接入 **Hermes Agent**（已验证 `NousResearch/hermes-agent v0.23.5+`），支持任意推送渠道（`qqbot`、`telegram`、`onebot`、`local` 等）。

> **不用 Hermes，或者用 OpenClaw / 其他 Agent / 跨机部署？**
> 请直接打开 [prompts/AGENT_INTEGRATION_PROMPT.md](../prompts/AGENT_INTEGRATION_PROMPT.md)，填写 3 行连接参数复制发给你的 Agent，让它自动探测环境并完成对接！

## 前置依赖

1. 已安装并启动上游 [Hermes Agent](https://github.com/NousResearch/hermes-agent) 及 `hermes-gateway`；
2. 已在 Hermes 中配置好至少一个大语言模型 API 与你偏好的推送插件（例如官方 `qqbot`、`telegram` 或社区 `onebot-platform`）；
3. 已部署 Life Assistant 服务端，并完成 `scripts/init_setup.py`（已生成 `config/tenants.yaml`）。

## 一键安装（全量 8 类任务 + 技能规范）

```bash
# 1. 先预览将创建的任务与目标路径（不写入磁盘）
python3 hermes/install.py --data-root /data/life-assistant --dry-run

# 2. 确认无误后执行正式安装（幂等，可重复运行刷新提示词，绝不删除你的其他任务）
python3 hermes/install.py --data-root /data/life-assistant

# 3. 端到端冒烟自检
bash hermes/verify_stack.sh
```

## 本安装器会自动完成什么？

1. 复制零依赖的 `la_runner.py` 与全球免 Key 天气脚本 `weather_open_meteo.py` 至 `~/.hermes/scripts/`；
2. 根据你的 `tenants.yaml` 动态渲染单人极简版 `~/.hermes/skills/productivity/life-assistant/SKILL.md`；
3. 持有 `~/.hermes/cron/.jobs.lock` 排他锁，幂等创建并校准 8 类核心定时任务：
   - `生活助手-早报`（天气 + 今日日程/待办/快递/纪念日）
   - `生活助手-晚报`（复盘完成项 + 待取快递 + 明早闹钟风险）
   - `生活助手-周复盘`（清理积压待办 + 作息与下周预告）
   - `生活助手-规则提醒`（`--no-agent` 零 Token 确定性告警）
   - `生活助手-收件箱处理`（处理拍照速记与高时效通知，支持服务端秒级原子唤醒）
   - `生活助手-精准直发`（`--no-agent` 零 Token 准点提醒，支持 30 秒投递器秒级触发）
   - `生活助手-自主思考`（按需二次思考便利贴，无事自动 `[SILENT]`）
   - `生活助手-思考脉搏`（午后/傍晚全局扫描，宁缺毋滥）

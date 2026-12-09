#!/usr/bin/env python3
"""
零依赖、免 API Key 全球天气查询脚本（基于 Open-Meteo 公开接口）。
供早报任务调用，支持任意城市名称与经纬度，仅使用 Python 标准库。
"""

from __future__ import annotations

import argparse
import json
import sys
import urllib.parse
import urllib.request
from typing import Any

WMO_DESC: dict[int, str] = {
    0: "晴",
    1: "大部晴朗",
    2: "多云",
    3: "阴",
    45: "有雾",
    48: "冻雾",
    51: "毛毛雨",
    53: "小雨",
    55: "中雨",
    56: "冻毛毛雨",
    57: "冻雨",
    61: "小雨",
    63: "中雨",
    65: "大雨",
    66: "小冻雨",
    67: "强冻雨",
    71: "小雪",
    73: "中雪",
    75: "大雪",
    77: "雪粒",
    80: "阵雨",
    81: "中阵雨",
    82: "强阵雨",
    85: "阵雪",
    86: "强阵雪",
    95: "雷阵雨",
    96: "雷阵雨伴冰雹",
    99: "强雷阵雨伴冰雹",
}


def fetch_weather(lat: float, lon: float, timezone: str = "Asia/Shanghai", timeout: int = 12) -> dict[str, Any]:
    params = {
        "latitude": f"{lat:.4f}",
        "longitude": f"{lon:.4f}",
        "current": "temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m",
        "daily": "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max",
        "timezone": timezone,
        "forecast_days": "2",
    }
    url = "https://api.open-meteo.com/v1/forecast?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"User-Agent": "LifeAssistant-Weather/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def format_weather(city: str, data: dict[str, Any]) -> str:
    cur = data.get("current") or {}
    daily = data.get("daily") or {}
    code = int(cur.get("weather_code", -1))
    desc = WMO_DESC.get(code, f"天气码 {code}")
    temp = cur.get("temperature_2m", "—")
    feel = cur.get("apparent_temperature", "—")
    rh = cur.get("relative_humidity_2m", "—")
    wind = cur.get("wind_speed_10m", "—")

    tmax = (daily.get("temperature_2m_max") or ["—"])[0]
    tmin = (daily.get("temperature_2m_min") or ["—"])[0]
    pop = (daily.get("precipitation_probability_max") or ["—"])[0]
    dcode = int((daily.get("weather_code") or [code])[0])
    ddesc = WMO_DESC.get(dcode, desc)

    lines = [
        f"地点：{city}",
        f"当前实况：{desc}，气温 {temp}°C（体感 {feel}°C），湿度 {rh}%，风速 {wind} km/h",
        f"今日预报：{ddesc}，{tmin}°C ~ {tmax}°C，最大降水概率 {pop}%",
    ]
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description="查询指定经纬度今日天气（Open-Meteo 免 Key）")
    parser.add_argument("--city", default="当前城市", help="城市/区域显示名")
    parser.add_argument("--lat", type=float, required=True, help="纬度")
    parser.add_argument("--lon", type=float, required=True, help="经度")
    parser.add_argument("--timezone", default="Asia/Shanghai", help="时区（默认 Asia/Shanghai）")
    args = parser.parse_args()

    try:
        data = fetch_weather(args.lat, args.lon, timezone=args.timezone)
        print(format_weather(args.city, data))
        return 0
    except Exception as exc:
        print(f"WEATHER_DATA_UNAVAILABLE ({exc})")
        return 0


if __name__ == "__main__":
    raise SystemExit(main())

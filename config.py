#!/usr/bin/env python3
"""Настройки приложения: загружаются из config.toml рядом со скриптом.

Использование:
    from config import load_settings
    settings = load_settings()
    settings.keyword          # ключевое слово
    settings.keyword_color    # цвет подсветки
    settings.silence_ms       # тишина (мс) для конца реплики / переноса строки
    settings.silence_rms      # уровень RMS, который считается тишиной
    settings.text_ip          # адрес раздачи расшифрованного текста
    settings.text_port        # TCP-порт раздачи текста

Если файл отсутствует или ключ не указан — используются значения по
умолчанию из dataclass Settings.
"""

from __future__ import annotations

import tomllib
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

CONFIG_PATH = Path(__file__).with_name("config.toml")

# Доступные цвета подсветки: имя -> ANSI-код foreground
HIGHLIGHT_COLORS = {
    "red": 31,
    "green": 32,
    "yellow": 33,
    "blue": 34,
    "magenta": 35,
    "cyan": 36,
    "white": 37,
}


@dataclass
class Settings:
    """Настройки voice_server.py."""

    # Ключевое слово (будильник): все вхождения в распознанном тексте
    # подсвечиваются в консоли. Пустая строка отключает поиск.
    keyword: str = "компьютер"
    # Имя цвета подсветки из HIGHLIGHT_COLORS
    keyword_color: str = "cyan"
    # Длительность тишины (мс), после которой печатается перенос строки
    # (конец реплики). 0 — отключить сегментацию: весь текст в одной строке.
    silence_ms: float = 800.0
    # Уровень RMS (в диапазоне [0, 1]), который считается тишиной. Для
    # тихих устройств-отправителей уменьшите (например, 0.003).
    silence_rms: float = 0.01
    # Потоковый контекст модели (мс): 160 / 320 / 640. Больше контекст —
    # точнее распознавание, но выше задержка. Ключ в TOML: future-context-ms.
    future_context_ms: int = 160
    # Адрес, на котором раздается расшифрованный текст (вторая часть
    # подключается к нему). Пустая строка отключает передачу текста.
    text_ip: str = "0.0.0.0"
    # TCP-порт раздачи текста.
    text_port: int = 6001

    @property
    def color_code(self) -> int:
        """ANSI-код цвета подсветки (cyan по умолчанию)."""
        return HIGHLIGHT_COLORS.get(self.keyword_color, 36)


def load_settings(path: Optional[Path] = None) -> Settings:
    """Читает config.toml; при отсутствии файла — значения по умолчанию."""
    path = path or CONFIG_PATH
    settings = Settings()
    if not path.exists():
        return settings
    try:
        with open(path, "rb") as f:
            data = tomllib.load(f)
    except OSError as exc:
        raise SystemExit(f"Не удалось прочитать настройки {path}: {exc}")
    except tomllib.TOMLDecodeError as exc:
        raise SystemExit(f"Некорректный TOML в {path}: {exc}")

    keyword = data.get("keyword", settings.keyword)
    if not isinstance(keyword, str):
        raise SystemExit(
            f"Настройки: 'keyword' должен быть строкой, получен {type(keyword).__name__}"
        )

    color = data.get("keyword_color", settings.keyword_color)
    if not isinstance(color, str) or color.lower() not in HIGHLIGHT_COLORS:
        raise SystemExit(
            f"Настройки: неизвестный цвет 'keyword_color'={color!r} "
            f"(доступны: {', '.join(sorted(HIGHLIGHT_COLORS))})"
        )

    settings.keyword = keyword
    settings.keyword_color = color.lower()

    silence_ms = data.get("silence_ms", settings.silence_ms)
    if (
        isinstance(silence_ms, bool)
        or not isinstance(silence_ms, (int, float))
        or silence_ms < 0
    ):
        raise SystemExit(
            f"Настройки: 'silence_ms' должен быть неотрицательным числом, "
            f"получен {silence_ms!r}"
        )
    settings.silence_ms = float(silence_ms)

    silence_rms = data.get("silence_rms", settings.silence_rms)
    if (
        isinstance(silence_rms, bool)
        or not isinstance(silence_rms, (int, float))
        or not 0.0 <= silence_rms <= 1.0
    ):
        raise SystemExit(
            f"Настройки: 'silence_rms' должен быть числом в диапазоне [0, 1], "
            f"получен {silence_rms!r}"
        )
    settings.silence_rms = float(silence_rms)

    # Ключ в TOML — через дефис (future-context-ms), поле — snake_case.
    future_ctx = data.get("future-context-ms", settings.future_context_ms)
    if (
        isinstance(future_ctx, bool)
        or not isinstance(future_ctx, int)
        or future_ctx <= 0
    ):
        raise SystemExit(
            f"Настройки: 'future-context-ms' должен быть положительным "
            f"целым числом, получен {future_ctx!r}"
        )
    settings.future_context_ms = future_ctx

    text_ip = data.get("text_ip", settings.text_ip)
    if not isinstance(text_ip, str):
        raise SystemExit(
            f"Настройки: 'text_ip' должен быть строкой, получен {type(text_ip).__name__}"
        )
    settings.text_ip = text_ip.strip()

    text_port = data.get("text_port", settings.text_port)
    if (
        isinstance(text_port, bool)
        or not isinstance(text_port, int)
        or not 0 < text_port < 65536
    ):
        raise SystemExit(
            f"Настройки: 'text_port' должен быть целым числом в диапазоне "
            f"(0, 65536), получен {text_port!r}"
        )
    settings.text_port = text_port

    return settings

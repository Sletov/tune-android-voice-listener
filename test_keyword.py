#!/usr/bin/env python3
"""Юнит-тест подсветки ключевого слова в выводе voice_server.py (без аудио).

Проверяет: загрузку config.toml, подсветку без учёта регистра, удерживание
хвоста (ключевое слово, разорванное границей чанков), многоклиентский режим
и отключение подсветки пустым ключевым словом.

Запуск: .venv\\Scripts\\python.exe test_keyword.py
"""

from __future__ import annotations

import contextlib
import io
import tempfile
from pathlib import Path
from types import SimpleNamespace

import voice_server
from config import load_settings


def make_session() -> voice_server.Session:
    """Сессия с фальшивым потоком (flush возвращает пустой текст)."""
    fake_stream = SimpleNamespace(flush=lambda: SimpleNamespace(text=""))
    return voice_server.Session(conn_id=1, address="test", stream=fake_stream)


def capture(fn) -> str:
    """Выполняет fn, перехватывая stdout."""
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        fn()
    return buf.getvalue()


def main() -> None:
    # 1. Загрузка настроек из config.toml
    settings = load_settings()
    assert settings.keyword == "компьютер", settings.keyword
    assert settings.keyword_color == "cyan", settings.keyword_color
    code = settings.color_code
    print(f"config OK: keyword={settings.keyword!r}, color={settings.keyword_color}")

    # 2. Подсветка без учёта регистра
    text = voice_server.highlight_keyword("включи Компьютер и слушай", settings)
    expected = f"включи \x1b[{code}mКомпьютер\x1b[0m и слушай"
    assert text == expected, repr(text)
    print("highlight OK (регистр не учитывается)")

    # 3. Живой режим: ключевое слово разорвано границей чанков
    session = make_session()
    deltas = ["Ничьих не требуя ", "компь", "ютер, счастлив ", "уж я"]

    def run_live() -> None:
        for d in deltas:
            voice_server.print_text(session, d, False, settings)
        voice_server.close_utterance(session, "e2e", False, settings)

    out = capture(run_live)
    expected = f"Ничьих не требуя \x1b[{code}mкомпьютер\x1b[0m, счастлив уж я\n"
    assert out == expected, repr(out)
    print("holdback OK (слово на границе чанков подсвечено целиком)")

    # 3b. Регрессия: слово целиком в одном чанке, но предыдущий чанк короткий —
    # старая логика (удержание len(keyword)-1 символов) разрезала слово пополам.
    session_rb = make_session()
    deltas_rb = ["включи ", "компьютер и ", "открой"]

    def run_regression() -> None:
        for d in deltas_rb:
            voice_server.print_text(session_rb, d, False, settings)
        voice_server.close_utterance(session_rb, "e2e", False, settings)

    out_rb = capture(run_regression)
    expected_rb = f"включи \x1b[{code}mкомпьютер\x1b[0m и открой\n"
    assert out_rb == expected_rb, repr(out_rb)
    print("holdback regression OK (граница чанков не режет слово)")

    # 3c. Удерживаемый хвост нечувствителен к регистру.
    session_case = make_session()

    def run_case() -> None:
        voice_server.print_text(session_case, "включи Компь", False, settings)
        voice_server.print_text(session_case, "ютер и открой", False, settings)
        voice_server.close_utterance(session_case, "e2e", False, settings)

    out_case = capture(run_case)
    expected_case = f"включи \x1b[{code}mКомпьютер\x1b[0m и открой\n"
    assert out_case == expected_case, repr(out_case)
    print("holdback case OK (хвост 'Компь' удержан, регистр сохранён)")

    # 4. Многоклиентский режим: строка печатается целой с тегом
    session2 = make_session()

    def run_multi() -> None:
        voice_server.print_text(session2, "включи ", True, settings)
        voice_server.print_text(session2, "компьютер", True, settings)
        voice_server.close_utterance(session2, "e2e", True, settings)

    out2 = capture(run_multi)
    expected2 = f"[1:test] включи \x1b[{code}mкомпьютер\x1b[0m\n"
    assert out2 == expected2, repr(out2)
    print("multi-client OK (строка с тегом и подсветкой)")

    # 5. Пустое ключевое слово — подсветка отключена
    settings_off = load_settings()
    settings_off.keyword = ""
    assert voice_server.highlight_keyword("компьютер", settings_off) == "компьютер"
    session3 = make_session()

    def run_off() -> None:
        voice_server.print_text(session3, "просто текст", False, settings_off)
        voice_server.close_utterance(session3, "e2e", False, settings_off)

    out3 = capture(run_off)
    assert out3 == "просто текст\n", repr(out3)
    print("empty keyword OK (подсветка отключена)")

    # 6. Неизвестный цвет в конфиге — понятная ошибка
    bad = Path(tempfile.mkdtemp()) / "bad.toml"
    bad.write_text('keyword = "тест"\nkeyword_color = "pink"\n', encoding="utf-8")
    try:
        load_settings(bad)
    except SystemExit as exc:
        print(f"config validation OK: {exc}")
    else:
        raise AssertionError("ожидался SystemExit при неизвестном цвете")

    print("\nВсе проверки пройдены.")


if __name__ == "__main__":
    main()

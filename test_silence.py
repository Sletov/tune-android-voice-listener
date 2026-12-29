#!/usr/bin/env python3
"""Тест сегментации строк по тишине (перенос строки только после тишины).

Проверяет исправление бага «перенос посреди фразы»:
- тихий голос (RMS ниже порога), но модель распознала текст — строка НЕ
  закрывается (старая чисто-RMS логика закрывала её посреди фразы);
- настоящая тишина (нет текста, низкий RMS) длительностью >= silence_ms —
  строка закрывается (печатается перенос);
- громкая речь и silence_ms=0 работают как и раньше.

Запуск: .venv\\Scripts\\python.exe test_silence.py
"""

from __future__ import annotations

import argparse
import contextlib
import io
from types import SimpleNamespace

import voice_server
from config import load_settings


class FakeStream:
    """Фейковый потоковый моделью: transcribe_partial отдаёт заданный текст."""

    def __init__(self) -> None:
        self.next_text = ""

    def transcribe_partial(self, tensor):  # tensor игнорируется
        return SimpleNamespace(text=self.next_text)

    def flush(self):
        return SimpleNamespace(text="")

    def reset_state(self) -> None:
        pass


def make_args(**over) -> argparse.Namespace:
    base = dict(
        chunk_ms=200,
        silence_rms=0.01,
        silence_ms=800,
        min_utterance_ms=300,
        head="e2e",
    )
    base.update(over)
    return argparse.Namespace(**base)


def feed(sess, args, settings, text: str, rms: float) -> str:
    """Кормит один чанк в process_chunk, перехватывает вывод."""
    sess.stream.next_text = text
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        voice_server.process_chunk(sess, None, rms, args, settings, False)
    return buf.getvalue()


def main() -> None:
    settings = load_settings()
    settings.keyword = ""  # отключаем подсветку/удержание — тест проще

    # 1. Тихий голос: RMS ниже порога (0.005 < 0.01), но модель слышит слова.
    #    Кормим 5 чанков (1000 мс) — по старой логике silence_ms дошёл бы до
    #    800 и закрыл строку посреди фразы. С исправлением строка живёт.
    args = make_args()
    sess = voice_server.Session(conn_id=1, address="t", stream=FakeStream())
    out_speech = ""
    for w in ["включи ", "компьютер ", "и ", "открой ", "браузер "]:
        out_speech += feed(sess, args, settings, w, rms=0.005)
    assert sess.line_open, "строка закрылась во время тихой речи!"
    assert sess.silence_ms == 0.0, f"тишина накапливается при речи: {sess.silence_ms}"
    assert "\n" not in out_speech, f"лишний перенос при тихой речи: {out_speech!r}"
    print("тихая речь OK (низкий RMS, но текст есть — строка не закрыта)")

    # 2. Настоящая тишина: нет текста, низкий RMS. После silence_ms строка
    #    закрывается (печатается перенос).
    out_sil = ""
    for _ in range(4):  # 4 * 200 мс = 800 мс >= silence_ms
        out_sil += feed(sess, args, settings, "", rms=0.001)
    assert not sess.line_open, "строка не закрылась после тишины!"
    assert "\n" in out_sil, f"нет переноса после тишины: {out_sil!r}"
    print("тишина OK (перенос строки после silence_ms)")

    # 3. Громкая речь (RMS выше порога) — тишина сбрасывается, строка живёт.
    sess2 = voice_server.Session(conn_id=1, address="t", stream=FakeStream())
    for w in ["привет ", "мир "]:
        feed(sess2, args, settings, w, rms=0.05)  # 0.05 > 0.01
    assert sess2.line_open
    assert sess2.silence_ms == 0.0
    print("громкая речь OK (RMS выше порога — считается речью)")

    # 4. Пауза-«затычка»: текст был, потом 1-2 тихих чанка без текста —
    #    ещё не закрываем (меньше silence_ms), даём фразе закончиться.
    sess3 = voice_server.Session(conn_id=1, address="t", stream=FakeStream())
    feed(sess3, args, settings, "фраза ", rms=0.05)
    feed(sess3, args, settings, "", rms=0.001)  # 200 мс тишины
    feed(sess3, args, settings, "", rms=0.001)  # 400 мс < 800
    assert sess3.line_open, "строка закрылась на короткой паузе!"
    print("короткая пауза OK (200-400 мс не рвут строку)")

    # 5. silence_ms=0 — сегментация отключена, строка никогда не закрывается.
    args_off = make_args(silence_ms=0)
    sess4 = voice_server.Session(conn_id=1, address="t", stream=FakeStream())
    for _ in range(10):
        feed(sess4, args_off, settings, "текст ", rms=0.001)
    assert sess4.line_open, "при silence_ms=0 строка не должна закрываться"
    print("silence_ms=0 OK (сегментация отключена)")

    print("\nВсе проверки пройдены.")


if __name__ == "__main__":
    main()

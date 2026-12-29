#!/usr/bin/env python3
"""
Часть 1 конвейера: приём raw PCM-аудио, расшифровка через GigaAM и
раздача готового текста по TCP.

Формат аудио (без заголовка):
    raw PCM, s16le (знаковое 16-бит, little-endian), mono, 16000 Hz.

Распознанный текст печатается в консоль по мере распознавания (локальный
мониторинг), а каждая законченная реплика дополнительно отправляется
всем подключённым приёмникам (вторая часть — text_receiver.py из
win-voice-control) одной строкой в кодировке UTF-8. Реплики разделяются
паузами (--silence-ms); при обрыве соединения остаток также сбрасывается
(flush) и, если он непустой, уходит приёмникам.

Аудио принимается в двух режимах:
    1. Сервер (по умолчанию): слушает --host:--port, отправитель подключается сам.
    2. Клиент (--connect HOST:PORT): подключается к устройству-отправителю
       и принимает PCM-поток, при обрыве переподключается автоматически.

Примеры запуска:
    python voice_server.py --host 0.0.0.0 --port 6000
    python voice_server.py --connect HOST:PORT
"""

from __future__ import annotations

import argparse
import errno
import os
import queue
import re
import socket
import sys
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

from config import CONFIG_PATH, Settings, load_settings

import numpy as np
import torch

try:
    import gigaam
    from gigaam import GigaAMStreaming
except ImportError as exc:
    sys.exit(
        f"Не удалось импортировать gigaam: {exc}\n"
        "Установите зависимости (внутри .venv):\n"
        '  pip install -e "<PATH_TO_GIGAAM>" --no-deps\n'
        '  pip install torch torchaudio "hydra-core==1.3.8" "omegaconf==2.3.1" '
        '"numpy>=2,<3" soundfile sentencepiece tqdm'
    )

SAMPLE_RATE = 16000
SAMPLE_BYTES = 2  # байт на образец s16le

PRINT_LOCK = threading.Lock()


def log(message: str) -> None:
    """Печатает служебное сообщение (потокобезопасно)."""
    with PRINT_LOCK:
        print(message, flush=True)


def enable_ansi_colors() -> None:
    """Включает поддержку ANSI-последовательностей в консоли Windows."""
    if os.name != "nt":
        return
    try:
        import ctypes

        kernel32 = ctypes.windll.kernel32
        handle = kernel32.GetStdHandle(-11)  # STD_OUTPUT_HANDLE
        mode = ctypes.c_uint32()
        if kernel32.GetConsoleMode(handle, ctypes.byref(mode)):
            # ENABLE_VIRTUAL_TERMINAL_PROCESSING
            kernel32.SetConsoleMode(handle, mode.value | 0x0004)
    except Exception:
        pass  # если VT не поддерживается — текст просто выведется без цвета


def highlight_keyword(text: str, settings: Settings) -> str:
    """Оборачивает вхождения ключевого слова (без учёта регистра) в цвет."""
    if not text or not settings.keyword:
        return text
    pattern = re.compile(re.escape(settings.keyword), re.IGNORECASE)
    return pattern.sub(
        lambda m: f"\x1b[{settings.color_code}m{m.group(0)}\x1b[0m",
        text,
    )


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=(
            "Приём аудио: raw PCM (s16le, mono, 16 kHz, без заголовка) "
            "-> GigaAM -> текст в консоль и приёмникам по TCP"
        ),
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument("--host", default="0.0.0.0", help="IP-адрес для привязки (режим сервера)")
    parser.add_argument("--port", type=int, default=6000, help="TCP-порт (режим сервера)")
    parser.add_argument(
        "--connect",
        default=None,
        metavar="HOST:PORT",
        help=(
            "Режим клиента: подключиться к устройству-отправителю (HOST или "
            "HOST:PORT, порт по умолчанию 6000) и принимать PCM-поток; при "
            "обрыве — автопереподключение. Игнорирует --host/--port"
        ),
    )
    parser.add_argument(
        "--config",
        default=None,
        metavar="PATH",
        help="Путь к файлу настроек (TOML); по умолчанию config.toml рядом со скриптом",
    )
    parser.add_argument(
        "--keyword",
        default=None,
        help=(
            "Ключевое слово, переопределяет 'keyword' из файла настроек; "
            "пустая строка отключает подсветку"
        ),
    )
    parser.add_argument(
        "--model",
        default="v4_rnnt",
        help="Имя модели GigaAM (v4_rnnt, multilingual_v2_rnnt) или путь к .ckpt",
    )
    parser.add_argument(
        "--device",
        default="auto",
        choices=["auto", "cuda", "cpu"],
        help="Устройство инференса (auto — CUDA при наличии, иначе CPU)",
    )
    parser.add_argument(
        "--head",
        default="e2e",
        choices=["e2e", "raw"],
        help="Голова декодирования двухголовых моделей: e2e — чистый текст, raw — дословная расшифровка",
    )
    parser.add_argument(
        "--language",
        default=None,
        help="Язык для мультиязычных моделей (например: ru, en)",
    )
    parser.add_argument(
        "--chunk-ms",
        type=int,
        default=200,
        help="Размер аудиочанка, подаваемого в модель (мс)",
    )
    parser.add_argument(
        "--future-context-ms",
        type=int,
        default=None,
        metavar="МС",
        help=(
            "Потоковый контекст модели: 160 / 320 / 640 мс. По умолчанию "
            "берётся из настроек (future-context-ms в config.toml)"
        ),
    )
    parser.add_argument(
        "--silence-ms",
        type=float,
        default=None,
        metavar="МС",
        help=(
            "Длительность тишины (мс) для конца реплики; 0 — отключить "
            "сегментацию. По умолчанию берётся из настроек (silence_ms)"
        ),
    )
    parser.add_argument(
        "--silence-rms",
        type=float,
        default=None,
        metavar="RMS",
        help=(
            "Уровень RMS (в диапазоне [-1, 1]), который считается тишиной. "
            "По умолчанию берётся из настроек (silence_rms)"
        ),
    )
    parser.add_argument(
        "--min-utterance-ms",
        type=float,
        default=300,
        help="Минимальная длительность реплики (мс) для срабатывания сегментации",
    )
    parser.add_argument(
        "--text-ip",
        default=None,
        metavar="ADDR",
        help=(
            "Адрес раздачи расшифрованного текста (вторая часть подключается "
            "сюда); пустая строка отключает передачу. По умолчанию берётся из "
            "настроек (text_ip в config.toml)"
        ),
    )
    parser.add_argument(
        "--text-port",
        type=int,
        default=None,
        metavar="ПОРТ",
        help=(
            "TCP-порт раздачи текста. По умолчанию берётся из настроек "
            "(text_port в config.toml)"
        ),
    )
    return parser.parse_args()


def pcm_to_tensor(pcm: bytes) -> Tuple[torch.Tensor, float]:
    """s16le-байты -> float32-тензор в диапазоне [-1, 1] и уровень RMS."""
    samples = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
    rms = float(np.sqrt(np.mean(samples * samples))) if samples.size else 0.0
    return torch.from_numpy(samples), rms


def pick_head_text(result: Any, head: str) -> str:
    """Достаёт новый текст из результата transcribe_partial/flush."""
    if isinstance(result, dict):
        if head in result:
            return result[head].text
        return next(iter(result.values())).text if result else ""
    return result.text


@dataclass
class Session:
    """Состояние одного подключения клиента (на стороне инференса)."""

    conn_id: int
    address: str
    stream: GigaAMStreaming
    silence_ms: float = 0.0
    utterance_ms: float = 0.0
    speech_ms: float = 0.0
    line_open: bool = False
    pending: str = ""
    # Накопленный текст текущей реплики (без подсветки) — уходит приёмникам
    # при закрытии реплики (close_utterance).
    utext: str = ""
    # Удержанный хвост живой строки: самый длинный хвост, являющийся
    # собственным началом ключевого слова (см. hold_back_length), чтобы
    # ключевое слово на границе чанков подсвечивалось целиком.
    tail: str = ""


def reader_loop(
    conn: socket.socket,
    address: str,
    conn_id: int,
    chunk_bytes: int,
    work_queue: "queue.Queue",
) -> None:
    """Читает PCM из сокета, режет на чанки и кладёт их в очередь инференса."""
    buffer = bytearray()
    try:
        while True:
            data = conn.recv(65536)
            if not data:
                break
            buffer.extend(data)
            while len(buffer) >= chunk_bytes:
                chunk = bytes(buffer[:chunk_bytes])
                del buffer[:chunk_bytes]
                work_queue.put((conn_id, pcm_to_tensor(chunk)))
        if len(buffer) >= SAMPLE_BYTES:
            # Хвост (окончание реплики) — в модель, далее flush при disconnect.
            even = len(buffer) // SAMPLE_BYTES * SAMPLE_BYTES
            work_queue.put((conn_id, pcm_to_tensor(bytes(buffer[:even]))))
    except OSError:
        pass
    finally:
        try:
            conn.close()
        except OSError:
            pass
        work_queue.put((conn_id, None))  # сигнал об отключении
        log(f"[{address}] Отключился")


def parse_connect(spec: str) -> Tuple[str, int]:
    """Разбирает --connect: 'HOST' (порт по умолчанию 6000) или 'HOST:PORT'."""
    if ":" in spec:
        host, _, port_str = spec.rpartition(":")
        try:
            port = int(port_str)
        except ValueError:
            raise SystemExit(
                f"Неверный формат --connect: {spec!r} (ожидается HOST или HOST:PORT)"
            )
        if not host or not 0 < port < 65536:
            raise SystemExit(f"Неверный --connect: {spec!r}")
    else:
        host, port = spec, 6000
    return host, port


def client_loop(
    host: str,
    port: int,
    conn_id: int,
    chunk_bytes: int,
    work_queue: "queue.Queue",
    stop_event: threading.Event,
    retry_s: float = 3.0,
) -> None:
    """Клиентский режим: подключение к устройству-отправителю, чтение PCM.

    При обрыве соединения шлёт в очередь сигнал сброса состояния модели
    и переподключается с паузой retry_s секунд.
    """
    while not stop_event.is_set():
        log(f"Подключаюсь к устройству-отправителю {host}:{port}...")
        try:
            conn = socket.create_connection((host, port), timeout=10)
        except OSError as exc:
            log(f"Не удалось подключиться: {exc}. Повтор через {retry_s:.0f} с...")
            if stop_event.wait(retry_s):
                break
            continue
        # create_connection оставляет сокет в режиме таймаута — возвращаем
        # блокирующий режим, иначе recv упадёт по timeout при паузе в аудио.
        conn.settimeout(None)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        log("Подключился, принимаю PCM-поток...")
        buffer = bytearray()
        try:
            while not stop_event.is_set():
                data = conn.recv(65536)
                if not data:
                    break
                buffer.extend(data)
                while len(buffer) >= chunk_bytes:
                    chunk = bytes(buffer[:chunk_bytes])
                    del buffer[:chunk_bytes]
                    work_queue.put((conn_id, pcm_to_tensor(chunk)))
            if len(buffer) >= SAMPLE_BYTES:
                even = len(buffer) // SAMPLE_BYTES * SAMPLE_BYTES
                work_queue.put((conn_id, pcm_to_tensor(bytes(buffer[:even]))))
        except OSError:
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass
            work_queue.put((conn_id, None))  # сигнал сброса состояния
        if stop_event.is_set():
            break
        log(f"Соединение с {host}:{port} разорвано. Переподключение через {retry_s:.0f} с...")
        if stop_event.wait(retry_s):
            break


def hold_back_length(tail: str, keyword: str) -> int:
    """Длина хвоста tail, который может быть началом ключевого слова.

    Возвращает длину самого длинного хвоста tail, являющегося собственным
    (короче ключевого слова) его началом, без учёта регистра. Именно этот
    хвост нельзя печатать: если следующий чанк продолжит слово, ключевое
    слово подсветится целиком; если нет — хвост допечатается при закрытии
    реплики. Пустая строка ( keyword не задано) — 0.
    """
    if not keyword or not tail:
        return 0
    kw = keyword.lower()
    tl = tail.lower()
    # Собственное начало: максимум len(kw)-1 символ.
    for n in range(min(len(kw) - 1, len(tl)), 0, -1):
        if tl[-n:] == kw[:n]:
            return n
    return 0


def print_text(
    session: Session, text: str, multi_client: bool, settings: Settings
) -> None:
    """Выводит распознанный текст с подсветкой ключевого слова.

    Один клиент — живой режим: текст печатается по мере поступления, но
    хвост, являющийся собственным началом ключевого слова (см.
    hold_back_length), удерживается — так ключевое слово, разорванное
    границей чанков, подсвечивается целиком.
    Несколько клиентов — копим в буфер и печатаем полной строкой при
    закрытии реплики, иначе фрагменты разных клиентов перемешиваются.
    """
    if not text:
        return
    session.line_open = True
    session.utext += text
    if multi_client:
        session.pending += text
        return
    session.tail += text
    hold = hold_back_length(session.tail, settings.keyword)
    if hold:
        printable = session.tail[: len(session.tail) - hold]
        session.tail = session.tail[len(printable) :]
    else:
        printable = session.tail
        session.tail = ""
    if printable:
        with PRINT_LOCK:
            print(highlight_keyword(printable, settings), end="", flush=True)


def close_utterance(
    session: Session,
    head: str,
    multi_client: bool,
    settings: Settings,
    do_flush: bool = True,
    hub: Optional[TextHub] = None,
) -> None:
    """Сбрасывает остаток текущей реплики и закрывает строку в консоли.

    do_flush=False — не запрашивать у модели остаток (например, при чистом
    молчании: иначе модель выдаёт артефакты вроде "Ohh." на тишине).
    Если задан hub — законченная реплика целиком (без ANSI-подсветки и
    тегов) отправляется приёмникам одной строкой UTF-8.
    """
    if do_flush:
        model_tail = session.stream.flush()
        print_text(
            session, pick_head_text(model_tail, head), multi_client, settings
        )
    if multi_client:
        if session.pending and do_flush:
            with PRINT_LOCK:
                print(
                    f"[{session.conn_id}:{session.address}] "
                    f"{highlight_keyword(session.pending, settings)}",
                    flush=True,
                )
        session.pending = ""
    else:
        # Дослов печатаем удержанный хвост живой строки (концовку реплики).
        if session.tail:
            with PRINT_LOCK:
                print(highlight_keyword(session.tail, settings), end="", flush=True)
            session.tail = ""
        if session.line_open:
            with PRINT_LOCK:
                print(flush=True)
    session.line_open = False
    # Реплика закончена: отправляем её текст приёмникам второй части.
    if hub is not None:
        utterance = session.utext.strip()
        if utterance:
            hub.broadcast(utterance)
    session.utext = ""


def process_chunk(
    session: Session,
    tensor: torch.Tensor,
    rms: float,
    args: argparse.Namespace,
    settings: Settings,
    multi_client: bool,
    hub: Optional[TextHub] = None,
) -> None:
    """Один чанк аудио: инференс + печать + сегментация по тишине."""
    result = session.stream.transcribe_partial(tensor)
    text = pick_head_text(result, args.head)
    print_text(session, text, multi_client, settings)

    session.utterance_ms += args.chunk_ms
    # Чанк считаем речью, если он достаточно громкий ИЛИ модель услышала в
    # нём текст. Второе условие защищает тихий голос с устройства-отправителя
    # (низкая громкость): даже при RMS ниже порога распознанный текст означает,
    # что фразу ещё говорят, — закрывать строку посреди неё нельзя.
    if rms >= args.silence_rms or text.strip():
        session.silence_ms = 0.0
        session.speech_ms += args.chunk_ms
    else:
        session.silence_ms += args.chunk_ms

    if (
        args.silence_ms > 0
        and session.line_open
        and session.silence_ms >= args.silence_ms
        and session.utterance_ms >= args.min_utterance_ms
    ):
        # Длинная пауза — реплика закончена: закрываем строку и сбрасываем состояние.
        close_utterance(session, args.head, multi_client, settings, hub=hub)
        session.stream.reset_state()
        session.silence_ms = 0.0
        session.utterance_ms = 0.0
        session.speech_ms = 0.0


def inference_loop(
    args: argparse.Namespace,
    sessions: Dict[int, Session],
    work_queue: "queue.Queue",
    stop_event: threading.Event,
    multi_client: threading.Event,
    settings: Settings,
    hub: Optional[TextHub] = None,
) -> None:
    """Однопоточный инференс модели: чанки всех клиентов обрабатываются по очереди."""
    while not stop_event.is_set():
        try:
            conn_id, payload = work_queue.get(timeout=0.5)
        except queue.Empty:
            continue
        session = sessions.get(conn_id)
        if session is None:
            continue
        if payload is None:  # соединение с отправителем закрыто
            # Если с прошлого закрытия не было речи — не просим у модели
            # остаток: на тишине она выдаёт артефакты.
            close_utterance(
                session,
                args.head,
                multi_client.is_set(),
                settings,
                do_flush=session.speech_ms > 0,
                hub=hub,
            )
            if args.connect:
                # Клиентский режим: сессия переживает переподключение —
                # просто сбрасываем состояние модели под новое аудио.
                session.stream.reset_state()
                session.silence_ms = 0.0
                session.utterance_ms = 0.0
                session.speech_ms = 0.0
                session.line_open = False
                session.pending = ""
            else:
                sessions.pop(conn_id, None)
            continue
        tensor, rms = payload
        try:
            process_chunk(
                session, tensor, rms, args, settings, multi_client.is_set(), hub=hub
            )
        except Exception as exc:  # noqa: BLE001 — не роняем сервер из-за чанка
            log(f"[{session.address}] Ошибка инференса: {exc!r}")
            sessions.pop(conn_id, None)


def resolve_device(name: str) -> str:
    if name != "auto":
        return name
    return "cuda" if torch.cuda.is_available() else "cpu"


def load_asr_model(args: argparse.Namespace) -> Tuple[Any, int]:
    """Загружает модель GigaAM один раз; возвращает (модель, контекст в мс)."""
    device = resolve_device(args.device)
    log(f"Загружаю модель {args.model!r} на устройстве {device}...")
    try:
        model = gigaam.load_model(args.model, device=device)
    except torch.cuda.OutOfMemoryError:
        if device != "cuda":
            raise
        log("Не хватило видеопамяти на GPU — переключаюсь на CPU")
        device = "cpu"
        model = gigaam.load_model(args.model, device=device)

    try:
        probe = GigaAMStreaming(model, future_context_ms=None)
    except ValueError as exc:
        raise SystemExit(
            f"Модель {args.model!r} не поддерживает потоковый режим ({exc}). "
            "Используйте v4_rnnt или multilingual_v2_rnnt."
        )
    supported = probe.supported_future_context_ms
    context = args.future_context_ms
    if context not in supported:
        log(
            f"Контекст {context} мс не поддерживается (доступны: {list(supported)}) "
            f"— использую {max(supported)} мс"
        )
        context = max(supported)

    available_heads = set(model.heads) if hasattr(model, "heads") else {""}
    if available_heads != {""} and args.head not in available_heads:
        log(
            f"Голова {args.head!r} недоступна для этой модели "
            f"(доступны: {sorted(available_heads)}) — использую {sorted(available_heads)[0]!r}"
        )
        args.head = sorted(available_heads)[0]

    log(
        f"Модель загружена. Потоковый контекст: {context} мс, "
        f"головы: {sorted(available_heads)}, использую голову: {args.head!r}"
    )
    return model, context


def local_ipv4_hints() -> str:
    """Список локальных IPv4-адресов для подсказки в сообщениях об ошибке."""
    hints = []
    try:
        hints = socket.gethostbyname_ex(socket.gethostname())[2]
    except OSError:
        pass
    if not hints:
        try:
            probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            probe.connect(("8.8.8.8", 80))  # пакет не отправляется
            hints = [probe.getsockname()[0]]
            probe.close()
        except OSError:
            pass
    visible = [h for h in hints if not h.startswith("127.")]
    return ", ".join(visible) if visible else "(не определены)"


def bind_server(host: str, port: int, flag: str = "--host") -> socket.socket:
    """Создаёт и привязывает слушающий сокет с понятной ошибкой при неудаче."""
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        server.bind((host, port))
    except OSError as exc:
        server.close()
        code = getattr(exc, "winerror", None) or exc.errno
        if code in (10048, errno.EADDRINUSE):
            reason = f"порт {port} уже занят другим процессом"
        else:
            reason = (
                f"IP-адрес {host} не назначен ни одному интерфейсу этого "
                f"компьютера ({exc.strerror or exc})"
            )
        raise SystemExit(
            f"{reason}.\n"
            f"Локальные IPv4-адреса: {local_ipv4_hints()}.\n"
            f"Укажите {flag} 0.0.0.0 (слушать все интерфейсы) или один из "
            "локальных адресов."
        )
    return server


class TextHub:
    """TCP-сервер раздачи расшифрованного текста приёмникам (части 2).

    Протокол простой: каждая законченная реплика — одна строка UTF-8,
    завершающаяся переводом строки. Подключиться может несколько приёмников;
    при рассылке каждую законченную реплику получают все. Если приёмник
    отключился или перестал читать (таймаут send_timeout_s), он удаляется.
    """

    def __init__(self, host: str, port: int, send_timeout_s: float = 5.0) -> None:
        self._lock = threading.Lock()
        self._clients: list[socket.socket] = []
        self._send_timeout_s = send_timeout_s
        self._stop = threading.Event()
        self.server = bind_server(host, port, flag="--text-ip")
        self.server.listen(16)
        self.server.settimeout(0.5)
        self._thread = threading.Thread(
            target=self._accept_loop, daemon=True, name="text-accept"
        )
        self._thread.start()

    def _accept_loop(self) -> None:
        while not self._stop.is_set():
            try:
                conn, addr = self.server.accept()
            except socket.timeout:
                continue
            except OSError:
                break  # сокет закрыт при остановке
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            with self._lock:
                self._clients.append(conn)
                count = len(self._clients)
            log(f"[текст] Подключился приёмник {addr[0]}:{addr[1]} (всего: {count})")

    def broadcast(self, text: str) -> None:
        """Отправляет реплику всем подключённым приёмникам одной строкой."""
        line = (text + "\n").encode("utf-8")
        dead: list[socket.socket] = []
        with self._lock:
            clients = list(self._clients)
        for conn in clients:
            try:
                conn.settimeout(self._send_timeout_s)
                conn.sendall(line)
            except OSError:
                dead.append(conn)
        if dead:
            with self._lock:
                for conn in dead:
                    if conn in self._clients:
                        self._clients.remove(conn)
                    try:
                        conn.close()
                    except OSError:
                        pass
            log(f"[текст] Приёмник отключён (всего: {len(self._clients)})")

    def close(self) -> None:
        self._stop.set()
        try:
            self.server.close()
        except OSError:
            pass
        with self._lock:
            for conn in self._clients:
                try:
                    conn.close()
                except OSError:
                    pass
            self._clients.clear()


def main() -> None:
    args = parse_args()
    if hasattr(sys.stdout, "reconfigure"):
        try:
            sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass

    # Настройки: файл TOML (путь можно переопределить --config),
    # ключевое слово при необходимости переопределяется через --keyword.
    settings = load_settings(Path(args.config) if args.config else CONFIG_PATH)
    if args.keyword is not None:
        settings.keyword = args.keyword
    # Параметры сегментации по тишине: флаги CLI имеют приоритет над config.toml.
    if args.silence_ms is not None:
        settings.silence_ms = args.silence_ms
    if args.silence_rms is not None:
        settings.silence_rms = args.silence_rms
    args.silence_ms = settings.silence_ms
    args.silence_rms = settings.silence_rms
    # Потоковый контекст модели: то же правило приоритета (CLI > config.toml).
    if args.future_context_ms is not None:
        settings.future_context_ms = args.future_context_ms
    args.future_context_ms = settings.future_context_ms
    # Адрес раздачи текста: то же правило приоритета (CLI > config.toml).
    if args.text_ip is not None:
        settings.text_ip = args.text_ip.strip()
    if args.text_port is not None:
        settings.text_port = args.text_port
    enable_ansi_colors()
    if settings.keyword:
        log(
            f"Ключевое слово: {settings.keyword!r} — будет подсвечиваться "
            f"в тексте ({settings.keyword_color})"
        )
    else:
        log("Ключевое слово: не задано — подсветка отключена")

    connect_target = parse_connect(args.connect) if args.connect else None

    # Привязка выполняется сразу — быстрая ошибка при неверном IP/порту,
    # до загрузки модели. В клиентском режиме (--connect) порт не привязывается.
    server = None if connect_target else bind_server(args.host, args.port)

    # Сервер раздачи текста: слушается в обоих режимах (и сервера аудио,
    # и клиента), порт привязывается так же сразу — до загрузки модели.
    text_hub = None
    if settings.text_ip:
        text_hub = TextHub(settings.text_ip, settings.text_port)
        log(
            f"Раздача текста: слушаю {settings.text_ip}:{settings.text_port} — "
            "законченные реплики уходят приёмникам строками UTF-8"
        )
    else:
        log("Раздача текста: отключена (text_ip пуст)")

    model, context_ms = load_asr_model(args)

    chunk_samples = max(1, args.chunk_ms * SAMPLE_RATE // 1000)
    chunk_bytes = chunk_samples * SAMPLE_BYTES

    sessions: Dict[int, Session] = {}
    sessions_lock = threading.Lock()
    work_queue: "queue.Queue" = queue.Queue()
    stop_event = threading.Event()
    multi_client = threading.Event()

    def new_session(conn_id: int, address: str) -> Session:
        stream = GigaAMStreaming(
            model, future_context_ms=context_ms, language=args.language
        )
        return Session(conn_id=conn_id, address=address, stream=stream)

    worker = threading.Thread(
        target=inference_loop,
        args=(args, sessions, work_queue, stop_event, multi_client, settings, text_hub),
        daemon=True,
        name="gigaam-inference",
    )
    worker.start()

    if connect_target:
        # ---- Клиентский режим: подключаемся к устройству-отправителю ----
        host, port = connect_target
        address = f"{host}:{port}"
        conn_id = 1
        with sessions_lock:
            sessions[conn_id] = new_session(conn_id, address)
        log(
            f"Клиентский режим: читаю аудио с {address} "
            f"(raw PCM s16le mono {SAMPLE_RATE} Hz, без заголовка)"
        )
        try:
            client_loop(host, port, conn_id, chunk_bytes, work_queue, stop_event)
        except KeyboardInterrupt:
            log("\nОстанавливаюсь...")
        finally:
            stop_event.set()
            worker.join(timeout=2)
            if text_hub is not None:
                text_hub.close()
        return

    assert server is not None  # режим сервера
    server.listen(16)
    server.settimeout(0.5)
    log(
        f"Слушаю {args.host}:{args.port} — raw PCM s16le mono {SAMPLE_RATE} Hz (без заголовка)"
    )
    log("Ожидаю подключение клиента... (Ctrl+C для остановки)")

    conn_id = 0
    try:
        while not stop_event.is_set():
            try:
                conn, addr = server.accept()
            except socket.timeout:
                continue
            conn_id += 1
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            address = f"{addr[0]}:{addr[1]}"
            with sessions_lock:
                sessions[conn_id] = new_session(conn_id, address)
                if len(sessions) >= 2:
                    multi_client.set()
            log(f"[{address}] Подключился (клиент №{conn_id})")
            threading.Thread(
                target=reader_loop,
                args=(conn, address, conn_id, chunk_bytes, work_queue),
                daemon=True,
                name=f"reader-{conn_id}",
            ).start()
    except KeyboardInterrupt:
        log("\nОстанавливаюсь...")
    finally:
        stop_event.set()
        server.close()
        worker.join(timeout=2)
        if text_hub is not None:
            text_hub.close()


if __name__ == "__main__":
    main()

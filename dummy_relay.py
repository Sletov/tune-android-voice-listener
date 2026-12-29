#!/usr/bin/env python3
"""Тестовый "отправитель" для проверки режима --connect у voice_server.

Слушает PORT и работает как простой TCP-релей: данные, полученные от одного
подключения, пересылаются всем остальным. Это позволяет проверить клиентский
режим без реального устройства: test_client шлёт аудио в релей, а
voice_server --connect принимает его из релея.

Запуск:
    python dummy_relay.py --port 6001
    python voice_server.py --connect 127.0.0.1:6001
    python test_client.py --port 6001
"""

from __future__ import annotations

import argparse
import socket
import threading


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1", help="Адрес привязки")
    parser.add_argument("--port", type=int, default=6001, help="TCP-порт")
    args = parser.parse_args()

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((args.host, args.port))
    srv.listen(8)
    print(f"Релей слушает {args.host}:{args.port}", flush=True)

    clients = set()
    lock = threading.Lock()

    def handle(conn: socket.socket, addr: tuple) -> None:
        print(f"+ подключение {addr}", flush=True)
        with lock:
            clients.add(conn)
        try:
            while True:
                data = conn.recv(65536)
                if not data:
                    break
                with lock:
                    targets = [c for c in clients if c is not conn]
                for c in targets:
                    try:
                        c.sendall(data)
                    except OSError:
                        pass
        except OSError:
            pass
        finally:
            with lock:
                clients.discard(conn)
            try:
                conn.close()
            except OSError:
                pass
            print(f"- отключение {addr}", flush=True)

    try:
        while True:
            conn, addr = srv.accept()
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            threading.Thread(target=handle, args=(conn, addr), daemon=True).start()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()

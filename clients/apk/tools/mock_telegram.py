#!/usr/bin/env python3
"""Servidor de prueba que imita lo minimo de la Bot API de Telegram.

Uso:  python mock_telegram.py        (escucha en 127.0.0.1:8099; MOCK_HOST para cambiarlo)
Variables opcionales: MOCK_KBPS=N (limita la lectura a N kB/s), MOCK_HOST.
MOCK_FALLAR=N: los primeros N pedidos sendDocument devuelven 500.
Los documentos recibidos se guardan en ./recibidos/NNN_<nombre>.
Cada pedido se escribe en la salida estandar y en mock.log.
"""
import json
import os
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

AQUI = os.path.dirname(os.path.abspath(__file__))
RECIBIDOS = os.path.join(AQUI, "recibidos")
LOG = os.path.join(AQUI, "mock.log")
PUERTO = 8099
HOST = os.environ.get("MOCK_HOST", "127.0.0.1")

lock = threading.Lock()
contador = 0
docs_vistos = 0
FALLAR = int(os.environ.get("MOCK_FALLAR", "0") or 0)
KBPS = int(os.environ.get("MOCK_KBPS", "0") or 0)  # limite de lectura del cuerpo de sendDocument


def registrar(tipo, detalle):
    linea = "%s %s %s" % (time.strftime("%Y-%m-%d %H:%M:%S"), tipo, detalle)
    with lock:
        print(linea, flush=True)
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(linea + "\n")


class Entrada:
    """Lector del cuerpo (con o sin Transfer-Encoding: chunked) como flujo de bytes."""

    def __init__(self, rfile, headers):
        self.rfile = rfile
        self.chunked = "chunked" in headers.get("Transfer-Encoding", "").lower()
        self.restante = int(headers.get("Content-Length", "0") or 0)
        self.chunk_rest = 0
        self.fin = False
        self.kbps = 0
        self.total = 0  # bytes de cuerpo recibidos

    def leer(self, n):
        datos = self._leer(n)
        self.total += len(datos)
        if self.kbps > 0 and datos:
            time.sleep(len(datos) / (self.kbps * 1000.0))
        return datos

    def _leer(self, n):
        if self.chunked:
            if self.fin:
                return b""
            if self.chunk_rest == 0:
                linea = self.rfile.readline()
                if not linea:
                    raise ConnectionError("conexion cortada antes del fin del cuerpo chunked")
                tam = int(linea.split(b";")[0].strip() or b"0", 16)
                if tam == 0:
                    # trailers hasta la linea vacia
                    while self.rfile.readline().strip():
                        pass
                    self.fin = True
                    return b""
                self.chunk_rest = tam
            datos = self.rfile.read(min(n, self.chunk_rest))
            if not datos:
                raise ConnectionError("conexion cortada en medio de un chunk")
            self.chunk_rest -= len(datos)
            if self.chunk_rest == 0:
                self.rfile.readline()  # CRLF final del chunk
            return datos
        if self.restante <= 0:
            return b""
        datos = self.rfile.read(min(n, self.restante))
        if not datos:
            raise ConnectionError("conexion cortada antes del Content-Length")
        self.restante -= len(datos)
        return datos

    def todo(self):
        partes = []
        while True:
            d = self.leer(65536)
            if not d:
                break
            partes.append(d)
        return b"".join(partes)


def procesar_multipart(entrada, boundary, destino_dir, estado):
    """Recorre el multipart en streaming; guarda el campo 'document' a disco.
    estado['ruta'] guarda la ruta del archivo en curso (para borrar el parcial).
    Devuelve (campos_texto, doc, completo)."""
    delim = b"\r\n--" + boundary
    buf = b"\r\n"  # el primer delimitador no lleva CRLF previo: se lo anteponemos
    campos = {}
    doc = None
    # estado: buscar delimitador -> leer cabeceras -> volcar cuerpo hasta delimitador
    fin_entrada = False
    completo = False

    def llenar():
        nonlocal buf, fin_entrada
        d = entrada.leer(65536)
        if not d:
            fin_entrada = True
        else:
            buf += d

    while True:
        # 1) delimitador
        while delim not in buf and not fin_entrada:
            llenar()
        i = buf.find(delim)
        if i < 0:
            break
        buf = buf[i + len(delim):]
        while len(buf) < 2 and not fin_entrada:
            llenar()
        if buf.startswith(b"--"):
            completo = True
            break  # delimitador final
        # 2) cabeceras de la parte
        while b"\r\n\r\n" not in buf and not fin_entrada:
            llenar()
        j = buf.find(b"\r\n\r\n")
        if j < 0:
            break
        cab = buf[:j].decode("utf-8", "replace")
        buf = buf[j + 4:]
        m = re.search(r'name="([^"]*)"', cab)
        nombre_campo = m.group(1) if m else ""
        m = re.search(r'filename="([^"]*)"', cab)
        fname = m.group(1) if m else None
        m = re.search(r"Content-Type:\s*([^\r\n]+)", cab, re.I)
        ctype = m.group(1).strip() if m else ""
        # 3) cuerpo hasta el proximo delimitador (sin acumularlo todo en memoria)
        if nombre_campo == "document" and fname is not None:
            seguro = re.sub(r"[^\w.\-]", "_", fname) or "sin_nombre"
            ruta = os.path.join(destino_dir, "%03d_%s" % (siguiente_numero(), seguro))
            tam = 0
            estado['ruta'] = ruta
            with open(ruta, "wb") as out:
                while True:
                    k = buf.find(delim)
                    if k >= 0:
                        out.write(buf[:k])
                        tam += k
                        buf = buf[k:]
                        break
                    if fin_entrada:
                        out.write(buf)
                        tam += len(buf)
                        buf = b""
                        break
                    # volcar todo salvo la cola que podria contener un delimitador partido
                    corte = len(buf) - len(delim)
                    if corte > 0:
                        out.write(buf[:corte])
                        tam += corte
                        buf = buf[corte:]
                    llenar()
            doc = (fname, ruta, ctype, tam)
        else:
            while delim not in buf and not fin_entrada:
                llenar()
            k = buf.find(delim)
            if k < 0:
                k = len(buf)
            campos[nombre_campo] = buf[:k].decode("utf-8", "replace")
            buf = buf[k:]
    return campos, doc, completo


_num = 0


def siguiente_numero():
    global _num
    with lock:
        _num += 1
        return _num


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def responder(self, codigo, cuerpo):
        datos = json.dumps(cuerpo).encode()
        self.send_response(codigo)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(datos)))
        self.end_headers()
        self.wfile.write(datos)

    def metodo(self):
        m = re.match(r"^/bot[^/]*/(\w+)", self.path)
        return m.group(1) if m else ""

    def servir_actualizacion(self):
        """GET /actualizacion/<archivo>: sirve archivos de la carpeta actualizacion/ junto al script."""
        from urllib.parse import unquote
        nombre = unquote(self.path.split("?", 1)[0][len("/actualizacion/"):])
        if not nombre or ".." in nombre or "/" in nombre or "\\" in nombre:
            registrar("GET", "/actualizacion/ rechazado %r" % nombre)
            self.responder(404, {"ok": False, "description": "no encontrado"})
            return
        ruta = os.path.join(AQUI, "actualizacion", nombre)
        if not os.path.isfile(ruta):
            registrar("GET", "/actualizacion/%s 404" % nombre)
            self.responder(404, {"ok": False, "description": "no encontrado"})
            return
        with open(ruta, "rb") as f:
            datos = f.read()
        tipo = "application/json" if nombre.endswith(".json") else (
            "application/vnd.android.package-archive" if nombre.endswith(".apk")
            else "application/octet-stream")
        registrar("GET", "/actualizacion/%s 200 %d bytes" % (nombre, len(datos)))
        self.send_response(200)
        self.send_header("Content-Type", tipo)
        self.send_header("Content-Length", str(len(datos)))
        self.end_headers()
        self.wfile.write(datos)

    def do_GET(self):
        if self.path.startswith("/actualizacion/"):
            self.servir_actualizacion()
        elif self.metodo() == "getUpdates":
            registrar("GET", "getUpdates")
            self.responder(200, {"ok": True, "result": []})
        else:
            self.responder(404, {"ok": False, "description": "no encontrado"})

    def do_POST(self):
        global docs_vistos
        metodo = self.metodo()
        entrada = Entrada(self.rfile, self.headers)
        if metodo == "sendMessage":
            cuerpo = entrada.todo().decode("utf-8", "replace")
            from urllib.parse import parse_qs
            q = parse_qs(cuerpo)
            texto = q.get("text", [""])[0]
            registrar("MSG", "chat=%s texto=%r" % (q.get("chat_id", [""])[0], texto))
            self.responder(200, {"ok": True, "result": {}})
        elif metodo == "sendDocument":
            ct = self.headers.get("Content-Type", "")
            m = re.search(r"boundary=([^;]+)", ct)
            if not m:
                entrada.todo()
                registrar("DOC", "ERROR sin boundary")
                self.responder(400, {"ok": False, "description": "sin multipart"})
                return
            os.makedirs(RECIBIDOS, exist_ok=True)
            boundary = m.group(1).strip().strip('"').encode()
            entrada.kbps = KBPS
            estado = {}
            try:
                campos, doc, completo = procesar_multipart(entrada, boundary, RECIBIDOS, estado)
                while entrada.leer(65536):  # drenar lo que sobre
                    pass
            except Exception as e:  # conexion cortada (p. ej. cancelacion)
                completo = False
                doc = None
                registrar("DOC", "INCOMPLETO bytes=%d (%s)" % (entrada.total, e))
                self.close_connection = True
                if estado.get("ruta"):
                    try:
                        os.remove(estado["ruta"])
                    except OSError:
                        pass
                return
            if not completo:
                if doc:
                    try:
                        os.remove(doc[1])
                    except OSError:
                        pass
                registrar("DOC", "INCOMPLETO bytes=%d (falta el cierre del multipart)" % entrada.total)
                self.responder(400, {"ok": False, "description": "multipart incompleto"})
                return
            with lock:
                docs_vistos += 1
                n = docs_vistos
            if n <= FALLAR:
                if doc:
                    try:
                        os.remove(doc[1])
                    except OSError:
                        pass
                registrar("DOC", "FALLA simulada (500) %d/%d" % (n, FALLAR))
                self.responder(500, {"ok": False, "description": "falla simulada"})
                return
            if doc is None:
                registrar("DOC", "ERROR sin campo document")
                self.responder(400, {"ok": False, "description": "falta document"})
                return
            registrar("DOC", "chat=%s nombre=%s tipo=%s tamano=%d guardado=%s" % (
                campos.get("chat_id", ""), doc[0], doc[2], doc[3], os.path.basename(doc[1])))
            self.responder(200, {"ok": True, "result": {}})
        else:
            entrada.todo()
            self.responder(404, {"ok": False, "description": "metodo no soportado"})


if __name__ == "__main__":
    srv = ThreadingHTTPServer((HOST, PUERTO), Handler)
    srv.daemon_threads = True
    registrar("INFO", "escuchando en %s:%d (MOCK_FALLAR=%d MOCK_KBPS=%d)" % (HOST, PUERTO, FALLAR, KBPS))
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass

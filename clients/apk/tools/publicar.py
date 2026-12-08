#!/usr/bin/env python3
"""Arma los archivos a publicar para la actualizacion: copia el APK y escribe version.json.

Uso: python publicar.py --apk <ruta.apk> --salida <carpeta> [--notas "texto"] [--aapt <ruta a aapt>]
No sube nada a ningun servidor.
"""
import argparse
import glob
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys


def buscar_aapt():
    base = os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk", "build-tools")
    cand = glob.glob(os.path.join(base, "*", "aapt.exe")) + glob.glob(os.path.join(base, "*", "aapt"))
    if not cand:
        sys.exit("No encontre aapt; pasalo con --aapt")
    return max(cand, key=os.path.getmtime)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", required=True)
    ap.add_argument("--salida", required=True)
    ap.add_argument("--notas", default="")
    ap.add_argument("--aapt")
    a = ap.parse_args()
    aapt = a.aapt or buscar_aapt()
    out = subprocess.run([aapt, "dump", "badging", a.apk], capture_output=True, text=True)
    if out.returncode != 0:
        sys.exit("aapt fallo: " + out.stderr.strip())
    m = re.search(r"versionCode='(\d+)' versionName='([^']*)'", out.stdout)
    if not m:
        sys.exit("No pude leer versionCode/versionName del APK")
    codigo, nombre = int(m.group(1)), m.group(2)
    h = hashlib.sha256()
    with open(a.apk, "rb") as f:
        for bloque in iter(lambda: f.read(1 << 20), b""):
            h.update(bloque)
    os.makedirs(a.salida, exist_ok=True)
    destino = "grabador-%s.apk" % nombre
    shutil.copyfile(a.apk, os.path.join(a.salida, destino))
    info = {
        "versionCode": codigo,
        "versionName": nombre,
        "apk": destino,
        "sha256": h.hexdigest(),
        "tamano": os.path.getsize(a.apk),
        "notas": a.notas,
    }
    texto = json.dumps(info, ensure_ascii=False)
    with open(os.path.join(a.salida, "version.json"), "w", encoding="utf-8", newline="") as f:
        f.write(texto)
    print("APK:", os.path.join(a.salida, destino))
    print("version.json:", texto)


main()

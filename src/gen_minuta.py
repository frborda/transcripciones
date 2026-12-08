#!/usr/bin/env python3
"""Genera una minuta formal en PDF a partir de un archivo Markdown.

El CONTENIDO (análisis de la reunión) lo redacta Claude Code en un .md;
este script solo lo maqueta. Soporta:
  # / ## / ###  encabezados
  **negrita**, *cursiva*, `código`, [texto](url) (solo el texto)
  listas con '-' o '*' y listas numeradas '1.'
  tablas Markdown (| a | b |)
  '---'  regla horizontal
  párrafos normales (los renglones consecutivos se unen en un solo párrafo)
  párrafos con etiqueta '**Etiqueta.** texto' (dos columnas en desktop)
  bloques '**Abierto:** ...' en recuadro de aviso

Opciones de presentación:
  --indice   agrega un índice clickeable (con número de página) con las
             secciones '##' (numeradas) tras el título; el cuerpo empieza
             en página nueva.
  --subtitulo "Reunión del 07/12/2026 · ~45 min · 4 participantes"
             se muestra como fila FECHA / DURACIÓN / PARTICIPANTES.

Estilo común (paleta, pie con «Página N de M», bloque de título): pdf_estilo.py.

Uso:
    python gen_minuta.py Minuta.md --out Minuta.pdf --titulo "Minuta - ..."
    python gen_minuta.py Definiciones.md --indice --titulo "Definiciones - ..."
"""
import argparse
import os
import re
import sys
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from reportlab.lib.units import mm
from reportlab.pdfbase.pdfmetrics import stringWidth
from reportlab.platypus import (
    Paragraph, Spacer, HRFlowable, PageBreak, Table, TableStyle, CondPageBreak, KeepTogether,
)
from reportlab.platypus.tableofcontents import TableOfContents

import pdf_estilo as E

SECCIONES_ABIERTAS = {"pendiente", "pendientes", "abierto", "temas abiertos",
                      "pendiente / abierto"}

RE_SEP_TABLA = re.compile(r"^\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?$")
RE_LABEL = re.compile(r"^\*\*([^*]+?)[.:]\*\*\s+(.+)$", re.S)
RE_VACIO = {"", "-", "—", "–"}


# ---------------------------------------------------------------- parser
def celdas_de(linea):
    s = linea.strip()
    if s.startswith("|"):
        s = s[1:]
    if s.endswith("|"):
        s = s[:-1]
    return [c.strip() for c in s.split("|")]


def parsear(texto):
    """Markdown -> lista de bloques (tuplas)."""
    lineas = texto.splitlines()
    bloques = []
    cur = None  # ('p', [lineas]) o ('li', tipo, num, [lineas])

    def cerrar():
        nonlocal cur
        if cur is None:
            return
        if cur[0] == "p":
            bloques.append(("p", " ".join(cur[1])))
        else:
            bloques.append(("li", cur[1], cur[2], " ".join(cur[3])))
        cur = None

    i = 0
    while i < len(lineas):
        s = lineas[i].strip()
        i += 1
        if not s:
            cerrar()
            continue
        if s == "#" or s.startswith("# "):
            cerrar(); bloques.append(("h1", s[1:].strip())); continue
        if s.startswith("### ") or s.startswith("#### "):
            cerrar(); bloques.append(("h3", s.lstrip("#").strip())); continue
        if s.startswith("## "):
            cerrar(); bloques.append(("h2", s[3:].strip())); continue
        if s in ("---", "***", "___"):
            cerrar(); bloques.append(("hr",)); continue
        if s.startswith("|") and i < len(lineas) and RE_SEP_TABLA.match(lineas[i].strip()):
            cerrar()
            enc = celdas_de(s)
            i += 1
            filas = []
            while i < len(lineas) and lineas[i].strip().startswith("|"):
                filas.append(celdas_de(lineas[i]))
                i += 1
            bloques.append(("tabla", enc, filas))
            continue
        m = re.match(r"^[-*+]\s+(.*)", s)
        if m:
            cerrar()
            cur = ("li", "bul", "", [m.group(1)])
            continue
        m = re.match(r"^(\d+)[.)]\s+(.*)", s)
        if m:
            cerrar()
            cur = ("li", "num", m.group(1), [m.group(2)])
            continue
        if cur is None:
            cur = ("p", [s])
        elif cur[0] == "p":
            cur[1].append(s)
        else:
            cur[3].append(s)
    cerrar()
    return bloques


# ---------------------------------------------------------------- estilos
def hacer_estilos(perfil):
    celu = perfil["nombre"] == "celu"
    fs, ld = (12, 17) if celu else (10.5, 15)
    S = {}
    S["fs"] = fs
    S["p"] = E.estilo("p", fontSize=fs, leading=ld, spaceAfter=6)
    S["li"] = E.estilo("li", fontSize=fs, leading=ld, leftIndent=14 if not celu else 13,
                       bulletIndent=2, spaceAfter=3)
    S["lin"] = E.estilo("lin", fontSize=fs, leading=ld, leftIndent=17, bulletIndent=0,
                        spaceAfter=3)
    S["h2"] = E.estilo("h2", fontName="Helvetica-Bold", fontSize=13.5 if celu else 13,
                       leading=17.5 if celu else 17, spaceBefore=14, spaceAfter=8,
                       keepWithNext=1)
    S["h3"] = E.estilo("h3", fontName="Helvetica-Bold", fontSize=11, leading=14.5,
                       textColor=E.GRIS_OSCURO, spaceBefore=8, spaceAfter=3, keepWithNext=1)
    S["lab_d"] = E.estilo("lab_d", fontName="Helvetica-Bold", fontSize=9.5, leading=13,
                          textColor=E.PRIMARIO_OSC)
    S["txt_d"] = E.estilo("txt_d", fontSize=10.5, leading=15)
    S["lab_c"] = E.estilo("lab_c", fontName="Helvetica-Bold", fontSize=10, leading=13,
                          textColor=E.PRIMARIO_OSC, spaceBefore=4, spaceAfter=1)
    S["sub_c"] = E.estilo("sub_c", fontName="Helvetica-Bold", fontSize=fs, leading=ld,
                          textColor=E.PRIMARIO_OSC, spaceBefore=6, spaceAfter=2,
                          keepWithNext=1)
    S["chico"] = E.estilo("chico", fontSize=9, leading=12, textColor=E.SECUNDARIO)
    S["th"] = E.estilo("th", fontName="Helvetica-Bold", fontSize=9, leading=12)
    S["td"] = E.estilo("td", fontSize=9.5, leading=12.5)
    S["ab_rot"] = E.estilo("ab_rot", fontName="Helvetica-Bold", fontSize=7.5, leading=10,
                           textColor=E.AVISO_TEXTO, spaceAfter=2)
    S["ab_txt"] = E.estilo("ab_txt", fontSize=fs, leading=ld)
    S["ab_par"] = E.estilo("ab_par", fontSize=fs, leading=ld, backColor=E.AVISO_FONDO,
                           borderPadding=(3, 5, 3, 5), spaceBefore=3, spaceAfter=9)
    S["toc"] = E.estilo("toc", rightIndent=12, fontSize=10 if celu else fs, leading=(14 if celu else ld) + 4)
    return S


# ---------------------------------------------------------------- piezas
def alto_de(parrafo, ancho, perfil):
    try:
        return parrafo.wrap(ancho, 100000)[1]
    except Exception:
        return 0


def caja_abierto(texto, S, perfil):
    """Recuadro de aviso; devuelve None si no entra de forma segura (se usa párrafo)."""
    W = E.ancho_util(perfil)
    resto = re.sub(r"^\*\*Abierto[^*]*\*\*[:.]?\s*", "", texto)
    if resto == texto:
        resto = re.sub(r"^\*\*Abierto[^*:]*:\s*", "", texto)
    if len(resto) > 1500:
        return None
    p = E.parr(resto, S["ab_txt"])
    if alto_de(p, W - 18, perfil) > 0.6 * E.alto_util(perfil):
        return None
    rot = E.parr_plano("ABIERTO", S["ab_rot"])
    t = Table([[[rot, p]]], colWidths=[W])
    t.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (-1, -1), E.AVISO_FONDO),
        ("LINEBEFORE", (0, 0), (0, -1), 3, E.AVISO_BARRA),
        ("LEFTPADDING", (0, 0), (-1, -1), 11),
        ("RIGHTPADDING", (0, 0), (-1, -1), 8),
        ("TOPPADDING", (0, 0), (-1, -1), 6),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 7),
    ]))
    t.spaceBefore = 3
    t.spaceAfter = 9
    return t


def tabla_etiquetas(filas, S, perfil):
    W = E.ancho_util(perfil)
    wl = 38 * mm
    datos = [[E.parr(l, S["lab_d"]), E.parr(t, S["txt_d"])] for l, t in filas]
    t = Table(datos, colWidths=[wl, W - wl])
    t.setStyle(TableStyle([
        ("VALIGN", (0, 0), (-1, -1), "TOP"),
        ("LINEBELOW", (0, 0), (-1, -1), 0.5, E.LINEA_SUAVE),
        ("LEFTPADDING", (0, 0), (0, -1), 0),
        ("RIGHTPADDING", (0, 0), (0, -1), 8),
        ("LEFTPADDING", (1, 0), (1, -1), 4),
        ("RIGHTPADDING", (1, 0), (1, -1), 0),
        ("TOPPADDING", (0, 0), (-1, -1), 6),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 6),
    ]))
    t.spaceAfter = 6
    return t


def tabla_md(enc, filas, S, perfil):
    """Desktop: una tabla por grupo (primera columna repetida), mismos anchos,
    encabezado solo en la primera; cada grupo se mantiene junto."""
    W = E.ancho_util(perfil)
    n = max([len(enc)] + [len(f) for f in filas])
    enc = enc + [""] * (n - len(enc))
    filas = [f + [""] * (n - len(f)) for f in filas]
    filas = [["" if c.strip() in RE_VACIO else c for c in f] for f in filas]
    enc = ["" if c.strip() in RE_VACIO else c for c in enc]
    # anchos: mínimo = celda más larga (tope 34 mm); el resto, según contenido
    tope = 34 * mm
    mins, pesos = [], []
    for c in range(n):
        mx, tot = 0, 0
        for j, fila in enumerate([enc] + filas):
            fuente = "Helvetica-Bold" if (j == 0 or c == 0) else "Helvetica"
            w_ = stringWidth(E.quitar_marcas(fila[c]), fuente, 9.5)
            mx = max(mx, w_)
            tot += len(fila[c])
        mins.append(min(mx + 14, tope))
        pesos.append(max(tot, 1))
    if sum(mins) > W:
        k = W / sum(mins)
        mins = [m * k for m in mins]
    resto = W - sum(mins)
    ancho = [mins[c] + resto * pesos[c] / float(sum(pesos)) for c in range(n)]
    # grupos de filas consecutivas con el mismo valor en la primera columna
    grupos = []
    for f in filas:
        if grupos and f[0] and f[0] == grupos[-1][0][0]:
            grupos[-1].append(f)
        elif grupos and not f[0] and grupos[-1][0][0]:
            grupos[-1].append(f)
        else:
            grupos.append([f])
    out = []
    for gi, g in enumerate(grupos):
        datos = []
        if gi == 0:
            datos.append([E.parr(c, S["th"]) for c in enc])
        for k_, f in enumerate(g):
            fila = []
            for c, v in enumerate(f):
                if c == 0:
                    v = ("**%s**" % v) if (k_ == 0 and v) else ""
                fila.append(E.parr(v, S["td"]))
            datos.append(fila)
        t = Table(datos, colWidths=ancho)
        est = [
            ("VALIGN", (0, 0), (-1, -1), "TOP"),
            ("LEFTPADDING", (0, 0), (-1, -1), 6),
            ("RIGHTPADDING", (0, 0), (-1, -1), 6),
            ("TOPPADDING", (0, 0), (-1, -1), 5),
            ("BOTTOMPADDING", (0, 0), (-1, -1), 5),
            ("LINEBELOW", (0, 0), (-1, -2), 0.5, E.LINEA_TENUE),
            ("LINEBELOW", (0, -1), (-1, -1), 0.5, E.LINEA),
        ]
        if gi == 0:
            est.append(("BACKGROUND", (0, 0), (-1, 0), E.FONDO_VIOLETA))
            est.append(("LINEBELOW", (0, 0), (-1, 0), 0.5, E.LINEA))
        t.setStyle(TableStyle(est))
        out.append(KeepTogether([t]))
    out.append(Spacer(1, 8))
    return out


def tabla_celu(enc, filas, S):
    """Celu: sin tabla. Agrupa por la primera columna; una viñeta por fila."""
    n = max([len(enc)] + [len(f) for f in filas])
    enc = enc + [""] * (n - len(enc))
    filas = [f + [""] * (n - len(f)) for f in filas]
    grupos = []
    indice = {}
    for f in filas:
        clave = f[0]
        if clave not in indice:
            indice[clave] = len(grupos)
            grupos.append((clave, []))
        grupos[indice[clave]][1].append(f)
    out = []
    bul = '<font color="%s">&bull;</font>' % E.hex_de(E.PRIMARIO)
    for clave, fs_ in grupos:
        if clave.strip() not in RE_VACIO:
            out.append(E.parr("**%s**" % clave if "**" not in clave else clave, S["sub_c"]))
        for f in fs_:
            segundo = f[1] if n > 1 else ""
            extra = []
            for c in range(2, n):
                if f[c].strip() not in RE_VACIO:
                    extra.append("%s: %s" % (enc[c], f[c]) if enc[c] else f[c])
            if n == 1:
                continue
            if segundo.strip() in RE_VACIO and not extra:
                continue
            piezas = []
            if segundo.strip() not in RE_VACIO:
                piezas.append(E.inline(segundo))
            html = " ".join(piezas)
            if extra:
                html += ('<br/><font size="9" color="%s">%s</font>'
                         % (E.hex_de(E.SECUNDARIO), E.inline(" · ".join(extra))))
            try:
                out.append(Paragraph("<bullet>%s</bullet>%s" % (bul, html), S["li"]))
            except Exception:
                out.append(E.parr(" ".join(f), S["li"], bullet=bul))
        if n == 1:
            continue
    return out


def construir(bloques, perfil, args, S, titulo_md):
    """Devuelve (flowables, etiqueta, nombre)."""
    celu = perfil["nombre"] == "celu"
    W = E.ancho_util(perfil)
    defecto = "DEFINICIONES" if (args.indice or "definicion" in Path(args.md).stem.lower()) \
        else "MINUTA"
    etiqueta, nombre = E.split_titulo(titulo_md, defecto)
    flow = list(E.bloque_titulo(perfil, etiqueta, nombre, E.parse_subtitulo(args.subtitulo)))

    secciones = [b for b in bloques if b[0] == "h2"]
    if args.indice:
        flow.append(Spacer(1, 4))
        flow.append(E.Encabezado("Índice", S["h2"], E.PRIMARIO))
        toc = TableOfContents()
        toc.levelStyles = [S["toc"]]
        toc.dotsMinLevel = -1 if celu else 0
        toc.rightColumnWidth = 30
        flow.append(toc)
        flow.append(PageBreak())

    bul_color = '<font color="%s">&bull;</font>' % E.hex_de(E.PRIMARIO)
    n_sec = 0
    i = 0
    nb = len(bloques)
    while i < nb:
        b = bloques[i]
        tipo = b[0]
        if tipo == "h1":
            i += 1
            continue
        if tipo == "h2":
            n_sec += 1
            nombre_sec = E.limpiar(b[1])
            visible = ("%d · %s" % (n_sec, b[1])) if args.indice else b[1]
            color = E.AVISO_BARRA if E.norm(E.quitar_marcas(b[1])) in SECCIONES_ABIERTAS \
                else E.PRIMARIO
            toc = None
            if args.indice:
                toc = (0, E.quitar_marcas(visible), "sec%d" % n_sec)
            sig = bloques[i + 1] if i + 1 < nb else None
            largo = sig is not None and (
                sig[0] == "tabla"
                or (sig[0] == "p" and (len(sig[1]) > 350 or (not celu and RE_LABEL.match(sig[1]))))
                or (sig[0] == "li" and len(sig[3]) > 350))
            if largo:
                # una tabla o un párrafo largo no se arrastra entero con el título
                flow.append(CondPageBreak(34 * mm))
            flow.append(E.Encabezado(visible, S["h2"], color, toc, keep=not largo))
            i += 1
            continue
        if tipo == "h3":
            flow.append(E.parr(b[1], S["h3"]))
            i += 1
            continue
        if tipo == "hr":
            flow.append(HRFlowable(width="100%", thickness=0.5, color=E.LINEA,
                                   spaceBefore=4, spaceAfter=6))
            i += 1
            continue
        if tipo == "li":
            _, kind, num, txt = b
            if kind == "num":
                bl = '<font color="%s">%s.</font>' % (E.hex_de(E.PRIMARIO), num)
                flow.append(E.parr(txt, S["lin"], bullet=bl))
            else:
                flow.append(E.parr(txt, S["li"], bullet=bul_color))
            i += 1
            continue
        if tipo == "tabla":
            _, enc, filas = b
            if celu:
                flow.extend(tabla_celu(enc, filas, S))
            else:
                flow.extend(tabla_md(enc, filas, S, perfil))
            i += 1
            continue
        # párrafo
        txt = b[1]
        if txt.startswith("**Abierto"):
            caja = caja_abierto(txt, S, perfil)
            if caja is not None:
                flow.append(caja)
            else:
                flow.append(E.parr(txt, S["ab_par"]))
            i += 1
            continue
        m = RE_LABEL.match(txt)
        if m and "**" not in m.group(1):
            etq, cuerpo = m.group(1).strip(), m.group(2).strip()
            if celu:
                if len(etq) <= 45:
                    flow.append(CondPageBreak(26 * mm))
                    flow.append(E.parr(etq, S["lab_c"]))
                    flow.append(E.parr(cuerpo, S["p"]))
                else:
                    flow.append(E.parr(txt, S["p"]))
                i += 1
                continue
            filas = []
            while i < nb and bloques[i][0] == "p":
                mm_ = RE_LABEL.match(bloques[i][1])
                if not (mm_ and "**" not in mm_.group(1)
                        and not bloques[i][1].startswith("**Abierto")):
                    break
                etq, cuerpo = mm_.group(1).strip(), mm_.group(2).strip()
                if len(etq) > 45 or len(cuerpo) > 1500:
                    break
                filas.append((etq, cuerpo))
                i += 1
            if filas:
                flow.append(tabla_etiquetas(filas, S, perfil))
            else:
                flow.append(E.parr(txt, S["p"]))
                i += 1
            continue
        txt = re.sub(r"^(\d+\.\d+\.)\s", r"**\1** ", txt)
        flow.append(E.parr(txt, S["p"]))
        i += 1
    return flow, etiqueta, nombre


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("md")
    ap.add_argument("--out", default=None)
    ap.add_argument("--titulo", default=None)
    ap.add_argument("--formato", default="desktop", choices=["desktop", "celu"],
                    help="desktop (A4) o celu (página angosta, letra grande)")
    ap.add_argument("--indice", action="store_true",
                    help="Índice clickeable con las secciones '##' tras el título")
    ap.add_argument("--subtitulo", default=None,
                    help='Línea de metadatos bajo el título (p. ej. "Reunión del 2/7 · 90 min")')
    args = ap.parse_args()

    src = Path(args.md)
    if not src.exists():
        print(f"ERROR: no existe {src}")
        return 1
    out = Path(args.out) if args.out else src.with_suffix(".pdf")
    perfil = E.PERFILES[args.formato]
    S = hacer_estilos(perfil)

    bloques = parsear(src.read_text(encoding="utf-8-sig"))
    titulo_md = args.titulo
    if not titulo_md:
        for b in bloques:
            if b[0] == "h1" and b[1]:
                titulo_md = b[1]
                break
    if not titulo_md:
        titulo_md = src.stem

    flow, etiqueta, nombre = construir(bloques, perfil, args, S, titulo_md)
    doc = E.DocBase(out, perfil, titulo_md)
    cm = E.hacer_canvas(perfil, etiqueta, nombre)
    if args.indice:
        doc.multiBuild(flow, canvasmaker=cm)
    else:
        doc.build(flow, canvasmaker=cm)
    print(f"Minuta generada: {out}  ({out.stat().st_size // 1024} KB)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

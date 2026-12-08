#!/usr/bin/env python3
"""Genera un PDF legible en celular a partir de Voz_hablantes.txt.

Cada intervención: nombre en color + hora pequeña + texto. Dos formatos:
desktop (A4) y celu (página angosta, letra grande). El estilo (paleta, pie con
«Página N de M», bloque de título) está en pdf_estilo.py.

Uso:
    python gen_pdf.py Voz_hablantes.txt "Reunión - Sistema GPD parlamentario"
    python gen_pdf.py Voz_hablantes.txt "Título" --formato celu --out salida.pdf
    python gen_pdf.py Voz_hablantes.txt "Título" --subtitulo "Reunión del 07/12/2026 · ~45 min · 4 participantes"
"""
import os
import re
import sys
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from reportlab.lib.units import mm
from reportlab.lib import colors
from reportlab.platypus import Paragraph, Spacer, Table, TableStyle, CondPageBreak

import pdf_estilo as E
from reportlab.platypus import Flowable


class Punto(Flowable):
    """Círculo lleno de 5 pt, centrado en la altura del nombre (primer renglón)."""

    def __init__(self, color, alto):
        Flowable.__init__(self)
        self.color, self.alto = color, alto

    def wrap(self, aW, aH):
        return 11, self.alto

    def draw(self):
        self.canv.setFillColor(self.color)
        self.canv.circle(2.5, self.alto - 7.2, 2.5, stroke=0, fill=1)


def parse(path: Path):
    bloques = re.split(r"\n\s*\n", path.read_text(encoding="utf-8-sig").strip())
    items = []
    for b in bloques:
        lineas = [l for l in b.splitlines() if l.strip()]
        if len(lineas) < 2:
            continue
        m = re.match(r"^\[([0-9:,]+)\]\s*(.+?):\s*$", lineas[0])
        if not m:
            continue
        ts_full = m.group(1)
        nombre = m.group(2)
        ts = ts_full.split(",")[0]  # HH:MM:SS
        texto = " ".join(l.strip() for l in lineas[1:]).strip()
        items.append((ts, nombre, texto))
    return items


def segundos(ts):
    try:
        partes = [int(x) for x in ts.split(":")]
    except ValueError:
        return 0
    s = 0
    for x in partes:
        s = s * 60 + x
    return s


def fmt_hora(seg, largo):
    h, r = divmod(int(seg), 3600)
    m, s = divmod(r, 60)
    if largo:
        return "%d:%02d:%02d" % (h, m, s)
    return "%02d:%02d" % (h * 60 + m, s)


def fmt_duracion(seg):
    minutos = max(1, int(round(seg / 60.0)))
    if minutos >= 60:
        return "~%d h %02d min" % (minutos // 60, minutos % 60)
    return "~%d min" % minutos


def fecha_de_nombre(nombre):
    m = re.search(r"_(\d{4})(\d{2})(\d{2})-\d{6}", nombre)
    if not m:
        return None
    a, mes, d = m.groups()
    if not (1 <= int(mes) <= 12 and 1 <= int(d) <= 31):
        return None
    return "%s/%s/%s" % (d, mes, a)


def main() -> int:
    import argparse
    ap = argparse.ArgumentParser(description="Genera el PDF de conversación por hablante")
    ap.add_argument("txt", nargs="?", default="Voz_hablantes.txt", help="Archivo <base>_hablantes.txt")
    ap.add_argument("titulo", nargs="?", default="Transcripción de la reunión", help="Título del PDF")
    ap.add_argument("--out", default=None, help="Ruta del PDF de salida (def: junto al txt)")
    ap.add_argument("--formato", default="desktop", choices=["desktop", "celu"],
                    help="desktop (A4) o celu (página angosta, letra grande)")
    ap.add_argument("--subtitulo", default=None,
                    help='Datos de la reunión, p. ej. "Reunión del 07/12/2026 · ~45 min · 4 participantes"')
    args = ap.parse_args()

    src = Path(args.txt)
    items = parse(src)
    if not items:
        print("No se pudo parsear el archivo de entrada", file=sys.stderr)
        return 1

    perfil = E.PERFILES[args.formato]
    celu = args.formato == "celu"
    _etiqueta, nombre_reunion = E.split_titulo(args.titulo, "CONVERSACIÓN")

    # colores por hablante en orden de aparición
    color_de = {}
    conteo = {}
    for _, nombre, _ in items:
        if nombre not in color_de:
            color_de[nombre] = colors.HexColor(E.HABLANTES[len(color_de) % len(E.HABLANTES)])
        conteo[nombre] = conteo.get(nombre, 0) + 1

    total_seg = max(segundos(it[0]) for it in items)
    largo = total_seg >= 3600

    # datos de la fila de título
    if args.subtitulo is not None and args.subtitulo.strip():
        sub = E.parse_subtitulo(args.subtitulo)
    else:
        datos = []
        fecha = fecha_de_nombre(src.name)
        if fecha:
            datos.append(("FECHA", fecha))
        datos.append(("DURACIÓN", fmt_duracion(total_seg)))
        datos.append(("PARTICIPANTES", str(len(color_de))))
        sub = ("datos", datos)

    if celu:
        fs_texto, ld_texto = 12.5, 17.5
        cols = 2
    else:
        fs_texto, ld_texto = 11, 15.5
        cols = 4
    W = E.ancho_util(perfil)

    out = Path(args.out) if args.out else src.with_suffix(".pdf")
    doc = E.DocBase(out, perfil, args.titulo)

    st_nota = E.estilo("nota", fontSize=8.5, leading=11.5, textColor=E.SECUNDARIO,
                       spaceBefore=8)
    st_texto = E.estilo("tx", fontSize=fs_texto, leading=ld_texto, spaceAfter=4)
    st_cab = E.estilo("cab", fontName="Helvetica-Bold", fontSize=fs_texto, leading=fs_texto + 4,
                      spaceBefore=9, spaceAfter=2)
    st_part = E.estilo("part", fontSize=10 if not celu else 10.5, leading=13.5)

    flow = list(E.bloque_titulo(perfil, "CONVERSACIÓN", nombre_reunion, sub))

    # participantes en grilla
    celdas = []
    ancho_celda = W / cols
    for nombre, col in color_de.items():
        hx = E.hex_de(col)
        n = conteo[nombre]
        etq = "intervención" if n == 1 else "intervenciones"
        p_ = Paragraph(
            '<font color="%s"><b>%s</b></font><br/>'
            '<font size="8" color="%s">%d %s</font>'
            % (hx, E.esc(E.limpiar(nombre)), E.hex_de(E.SECUNDARIO), n, etq), st_part)
        c_ = Table([[Punto(col, st_part.leading), p_]], colWidths=[11, ancho_celda - 6 - 11])
        c_.setStyle(TableStyle([
            ("LEFTPADDING", (0, 0), (-1, -1), 0), ("RIGHTPADDING", (0, 0), (-1, -1), 0),
            ("TOPPADDING", (0, 0), (-1, -1), 0), ("BOTTOMPADDING", (0, 0), (-1, -1), 0),
            ("VALIGN", (0, 0), (-1, -1), "TOP")]))
        celdas.append(c_)
    filas = []
    for i in range(0, len(celdas), cols):
        fila = celdas[i:i + cols]
        fila += [""] * (cols - len(fila))
        filas.append(fila)
    grilla = Table(filas, colWidths=[W / cols] * cols)
    grilla.setStyle(TableStyle([
        ("LEFTPADDING", (0, 0), (-1, -1), 0),
        ("RIGHTPADDING", (0, 0), (-1, -1), 6),
        ("TOPPADDING", (0, 0), (-1, -1), 2),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 6),
        ("VALIGN", (0, 0), (-1, -1), "TOP"),
    ]))
    flow.append(grilla)
    flow.append(Paragraph("Transcripción automática: puede contener errores.", st_nota))
    flow.append(Spacer(1, 6))

    # cuerpo: el nombre (con la hora) solo cuando cambia el hablante
    ultimo = None
    for ts, nombre, texto in items:
        col = color_de[nombre]
        if nombre != ultimo:
            flow.append(CondPageBreak(9 + fs_texto + 4 + 2 + 3 * ld_texto))
            hora = fmt_hora(segundos(ts), largo)
            flow.append(Paragraph(
                '<font color="%s">%s</font> <font name="Helvetica" size="8" color="%s">%s</font>'
                % (E.hex_de(col), E.esc(E.limpiar(nombre)), E.hex_de(E.SECUNDARIO), hora),
                st_cab))
            ultimo = nombre
        flow.append(E.parr_plano(texto, st_texto))

    doc.build(flow, canvasmaker=E.hacer_canvas(perfil, "CONVERSACIÓN", nombre_reunion))
    print(f"PDF generado: {out}  ({out.stat().st_size//1024} KB)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

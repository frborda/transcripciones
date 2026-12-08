# -*- coding: utf-8 -*-
"""Estilo común de los PDF (gen_pdf.py y gen_minuta.py).

Paleta de la app (violeta Odoo), perfiles de página, pie con «Página N de M»,
bloque de título, limpieza de caracteres y marcas Markdown en línea.
Solo usa ReportLab y la biblioteca estándar; fuentes Helvetica y ZapfDingbats.
"""
import re
import unicodedata

from reportlab.lib import colors
from reportlab.lib.enums import TA_LEFT
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle
from reportlab.lib.units import mm
from reportlab.pdfbase.pdfmetrics import stringWidth
from reportlab.pdfgen import canvas as _canvas
from reportlab.platypus import (
    BaseDocTemplate, PageTemplate, Frame, Paragraph, Spacer, Table, TableStyle,
    Flowable,
)

# ---------------------------------------------------------------- paleta
PRIMARIO = colors.HexColor("#71639E")
PRIMARIO_OSC = colors.HexColor("#5D5287")
SOBRE_BANDA = colors.HexColor("#E3DEEF")
TEXTO = colors.HexColor("#212529")
SECUNDARIO = colors.HexColor("#6C757D")
LINEA = colors.HexColor("#DEE2E6")
LINEA_SUAVE = colors.HexColor("#E9ECEF")
LINEA_TENUE = colors.HexColor("#EEF0F2")
FONDO = colors.HexColor("#F8F9FA")
FONDO_VIOLETA = colors.HexColor("#F1EEF6")
AVISO_FONDO = colors.HexColor("#FFF8E1")
AVISO_BARRA = colors.HexColor("#E0A800")
AVISO_TEXTO = colors.HexColor("#8A6100")
GRIS_OSCURO = colors.HexColor("#495057")

HABLANTES = ["#71639E", "#017E84", "#C2410C", "#2563EB", "#B91C5C", "#4D7C0F"]

PERFILES = {
    "desktop": {
        "nombre": "desktop", "pagesize": A4,
        "ml": 18 * mm, "mt": 16 * mm, "mb": 18 * mm,
        "tit_fs": 20, "tit_ld": 24,
        "dato_fs": 10.5,
        "pie_linea": 12 * mm, "pie_texto": 8 * mm,
    },
    "celu": {
        "nombre": "celu", "pagesize": (98 * mm, 175 * mm),
        "ml": 7 * mm, "mt": 8 * mm, "mb": 11 * mm,
        "tit_fs": 15, "tit_ld": 19,
        "dato_fs": 10,
        "pie_linea": 7.5 * mm, "pie_texto": 4.5 * mm,
    },
}


def ancho_util(perfil):
    return perfil["pagesize"][0] - 2 * perfil["ml"]


def alto_util(perfil):
    return perfil["pagesize"][1] - perfil["mt"] - perfil["mb"]


def hex_de(color):
    return "#" + color.hexval()[2:]


# ---------------------------------------------------------------- texto
_MAPA = [
    ("↔", "<->"), ("→", "->"), ("←", "<-"),
    ("≥", ">="), ("≤", "<="), ("≠", "!="),
    ("✓", "[x]"), ("✔", "[x]"), ("✅", "[x]"),
    ("☐", "[ ]"),
    ("✗", "[no]"), ("✘", "[no]"), ("❌", "[no]"),
    (" ", " "), (" ", " "), (" ", " "),
    (" ", " "), (" ", " "), (" ", " "),
    ("‑", "-"), ("−", "-"), ("‐", "-"),
]


def limpiar(t):
    """Reemplaza lo que Helvetica (Windows-1252) no tiene; quita lo no representable."""
    if t is None:
        return ""
    for a, b in _MAPA:
        t = t.replace(a, b)
    out = []
    for ch in t:
        if ch in "\r\n\t":
            out.append(" ")
            continue
        if ord(ch) < 32:
            continue
        try:
            ch.encode("cp1252")
        except UnicodeEncodeError:
            continue
        out.append(ch)
    return "".join(out)


def esc(t):
    return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def inline(t):
    """Markdown en línea -> marcado de ReportLab (ya limpio y escapado)."""
    t = limpiar(t)
    codigos = []

    def _cod(m):
        codigos.append(m.group(1))
        return "\x00%d\x00" % (len(codigos) - 1)

    t = re.sub(r"`([^`]+)`", _cod, t)
    t = re.sub(r"\[([^\]]+)\]\(([^)]*)\)", r"\1", t)
    t = esc(t)
    t = re.sub(r"\*\*(.+?)\*\*", r"<b>\1</b>", t)
    t = re.sub(r"(?<![\w*])\*(?![\s*])(.+?)(?<![\s*])\*(?![\w*])", r"<i>\1</i>", t)
    t = re.sub(r"\x00(\d+)\x00",
               lambda m: '<font face="Courier">%s</font>' % esc(codigos[int(m.group(1))]),
               t)
    return t


def quitar_marcas(t):
    t = limpiar(t)
    t = re.sub(r"`([^`]+)`", r"\1", t)
    t = re.sub(r"\[([^\]]+)\]\(([^)]*)\)", r"\1", t)
    t = t.replace("**", "")
    return t


def parr(texto_md, estilo, bullet=None):
    """Paragraph a partir de Markdown en línea; si el marcado falla, texto plano."""
    html = inline(texto_md)
    if bullet is not None:
        html = "<bullet>%s</bullet>%s" % (bullet, html)
    try:
        return Paragraph(html, estilo)
    except Exception:
        plano = esc(quitar_marcas(texto_md))
        try:
            return Paragraph(plano, estilo)
        except Exception:
            return Paragraph("", estilo)


def parr_plano(texto, estilo):
    """Paragraph de texto sin Markdown (solo limpieza y escape)."""
    return Paragraph(esc(limpiar(texto)), estilo)


def norm(t):
    t = unicodedata.normalize("NFD", t.lower())
    return "".join(c for c in t if unicodedata.category(c) != "Mn").strip()


def estilo(nombre, **kw):
    base = dict(fontName="Helvetica", fontSize=10.5, leading=15, textColor=TEXTO,
                alignment=TA_LEFT, spaceBefore=0, spaceAfter=0)
    base.update(kw)
    return ParagraphStyle(nombre, **base)


# ---------------------------------------------------------------- encabezado con barra
class Encabezado(Flowable):
    """Título de sección: barra vertical a la izquierda y línea fina debajo."""

    def __init__(self, texto_md, st, color_barra, toc=None, keep=True):
        Flowable.__init__(self)
        self.p = parr(texto_md, st)
        self.color_barra = color_barra
        self.keepWithNext = 1 if keep else 0
        self.spaceBefore = st.spaceBefore
        self.spaceAfter = st.spaceAfter
        if toc is not None:
            self._toc = toc

    def wrap(self, aW, aH):
        _w, h = self.p.wrap(aW - 9, aH)
        self.width = aW
        self.height = h
        return aW, h

    def draw(self):
        c = self.canv
        c.saveState()
        c.setFillColor(self.color_barra)
        c.rect(0, -1, 3, self.height + 2, stroke=0, fill=1)
        c.setStrokeColor(LINEA)
        c.setLineWidth(0.5)
        c.line(0, -4, self.width, -4)
        c.restoreState()
        self.p.drawOn(c, 9, 0)


# ---------------------------------------------------------------- documento
class DocBase(BaseDocTemplate):
    """Documento con un solo marco sin relleno; avisa al índice de cada encabezado."""

    def __init__(self, ruta, perfil, titulo, **kw):
        BaseDocTemplate.__init__(
            self, str(ruta), pagesize=perfil["pagesize"],
            leftMargin=perfil["ml"], rightMargin=perfil["ml"],
            topMargin=perfil["mt"], bottomMargin=perfil["mb"],
            title=limpiar(titulo), author="Transcripciones", **kw)
        marco = Frame(perfil["ml"], perfil["mb"], ancho_util(perfil), alto_util(perfil),
                      leftPadding=0, rightPadding=0, topPadding=0, bottomPadding=0,
                      id="cuerpo")
        self.addPageTemplates([PageTemplate(id="pagina", frames=[marco])])

    def _buscar_toc(self, f, prof=0):
        toc = getattr(f, "_toc", None)
        if toc is not None:
            return toc
        if prof < 3:
            for h in getattr(f, "_content", None) or []:
                r = self._buscar_toc(h, prof + 1)
                if r is not None:
                    return r
        return None

    def afterFlowable(self, flowable):
        toc = self._buscar_toc(flowable)
        if toc is not None:
            nivel, texto, clave = toc
            self.canv.bookmarkPage(clave)
            self.canv.addOutlineEntry(texto, clave, level=nivel, closed=False)
            self.notify("TOCEntry", (nivel, texto, self.page, clave))


def hacer_canvas(perfil, tipo, nombre):
    """Canvas con pie: línea fina, «TIPO · nombre» a la izquierda y página N de M."""
    celu = perfil["nombre"] == "celu"
    izq_total = limpiar(tipo) + (" · " + limpiar(nombre) if nombre else "")
    pagesize = perfil["pagesize"]
    x0 = perfil["ml"]
    x1 = pagesize[0] - perfil["ml"]

    class _Numerado(_canvas.Canvas):
        def __init__(self, *a, **k):
            _canvas.Canvas.__init__(self, *a, **k)
            self._estados = []

        def showPage(self):
            self._estados.append(dict(self.__dict__))
            self._startPage()

        def save(self):
            total = len(self._estados)
            for st in self._estados:
                self.__dict__.update(st)
                self._dibujar_pie(total)
                _canvas.Canvas.showPage(self)
            _canvas.Canvas.save(self)

        def _dibujar_pie(self, total):
            n = self._pageNumber
            self.saveState()
            self.setStrokeColor(LINEA)
            self.setLineWidth(0.5)
            self.line(x0, perfil["pie_linea"], x1, perfil["pie_linea"])
            self.setFont("Helvetica", 7.5)
            self.setFillColor(SECUNDARIO)
            der = ("%d / %d" % (n, total)) if celu else ("Página %d de %d" % (n, total))
            self.drawRightString(x1, perfil["pie_texto"], der)
            libre = (x1 - x0) - stringWidth(der, "Helvetica", 7.5) - 12
            izq = (limpiar(tipo) if celu else izq_total)
            if celu:
                izq = limpiar(tipo)
            if stringWidth(izq, "Helvetica", 7.5) > libre:
                while izq and stringWidth(izq + "…", "Helvetica", 7.5) > libre:
                    izq = izq[:-1]
                izq = izq.rstrip() + "…"
            self.drawString(x0, perfil["pie_texto"], izq)
            self.restoreState()

    return _Numerado


# ---------------------------------------------------------------- título
def split_titulo(titulo, defecto=""):
    """'Tipo: Nombre', 'Tipo — Nombre' o 'Tipo - Nombre' -> (ETIQUETA, nombre)."""
    t = limpiar(titulo).strip()
    mejor = None
    for sep in (": ", "—", " - ", " – "):
        i = t.find(sep)
        if i > 0 and (mejor is None or i < mejor[0]):
            mejor = (i, sep)
    if mejor is not None and mejor[0] <= 30:
        i, sep = mejor
        etiqueta = t[:i].strip()
        nombre = t[i + len(sep):].strip()
        if etiqueta and nombre:
            return etiqueta.upper(), nombre
    return defecto.upper(), t


def parse_subtitulo(sub):
    """Devuelve ('datos', [(rotulo, valor), ...]), ('linea', texto) o None."""
    if sub is None:
        return None
    s = limpiar(sub).strip()
    if not s:
        return None
    partes = [x.strip() for x in s.split(" · ")]
    if len(partes) == 3 and all(partes):
        fecha = re.sub(r"^Reunión (del|de la|de)\s+", "", partes[0], flags=re.I)
        dur = partes[1]
        part = re.sub(r"\s+participantes?$", "", partes[2], flags=re.I)
        return ("datos", [("FECHA", fecha), ("DURACIÓN", dur), ("PARTICIPANTES", part)])
    return ("linea", s)


def bloque_titulo(perfil, etiqueta, nombre, subtitulo):
    """Banda violeta + fila de datos. `subtitulo`: salida de parse_subtitulo o lista
    de (rotulo, valor) ya armada."""
    W = ancho_util(perfil)
    st_et = estilo("tb_et", fontName="Helvetica-Bold", fontSize=8.5, leading=11,
                   textColor=SOBRE_BANDA)
    st_no = estilo("tb_no", fontName="Helvetica-Bold", fontSize=perfil["tit_fs"],
                   leading=perfil["tit_ld"], textColor=colors.white)
    celda = []
    if etiqueta:
        celda.append(parr_plano(etiqueta, st_et))
        celda.append(Spacer(1, 4))
    celda.append(parr_plano(nombre, st_no))
    banda = Table([[celda]], colWidths=[W])
    banda.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (-1, -1), PRIMARIO),
        ("LEFTPADDING", (0, 0), (-1, -1), 14),
        ("RIGHTPADDING", (0, 0), (-1, -1), 14),
        ("TOPPADDING", (0, 0), (-1, -1), 14),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 14),
        ("VALIGN", (0, 0), (-1, -1), "TOP"),
    ]))
    flow = [banda]
    if not subtitulo:
        flow.append(Spacer(1, 6))
        return flow
    if isinstance(subtitulo, tuple):
        tipo, valor = subtitulo
    else:
        tipo, valor = "datos", subtitulo
    if tipo == "datos" and valor:
        st_rot = estilo("tb_rot", fontName="Helvetica-Bold", fontSize=7, leading=9,
                        textColor=SECUNDARIO)
        st_val = estilo("tb_val", fontName="Helvetica-Bold", fontSize=perfil["dato_fs"],
                        leading=perfil["dato_fs"] + 3.5)
        celdas = [[parr_plano(r, st_rot), Spacer(1, 2), parr_plano(v, st_val)]
                  for r, v in valor]
        fila = Table([celdas], colWidths=[W / len(celdas)] * len(celdas))
        fila.setStyle(TableStyle([
            ("BACKGROUND", (0, 0), (-1, -1), FONDO),
            ("LINEBELOW", (0, 0), (-1, -1), 0.5, LINEA),
            ("LEFTPADDING", (0, 0), (-1, -1), 14 if perfil["nombre"] == "desktop" else 9),
            ("RIGHTPADDING", (0, 0), (-1, -1), 6),
            ("TOPPADDING", (0, 0), (-1, -1), 8),
            ("BOTTOMPADDING", (0, 0), (-1, -1), 8),
            ("VALIGN", (0, 0), (-1, -1), "TOP"),
        ]))
        flow.append(fila)
    elif tipo == "linea" and valor:
        st_l = estilo("tb_lin", fontSize=9.5, leading=13, textColor=SECUNDARIO,
                      spaceBefore=6)
        flow.append(parr_plano(valor, st_l))
    flow.append(Spacer(1, 8))
    return flow

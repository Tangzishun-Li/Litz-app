"""Reproduce the offline sample EPUB using only the Python standard library."""
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED, ZIP_STORED
from html import escape

base = Path(__file__).resolve().parent
dest = base.parents[2] / 'app/src/main/assets/library/north.epub'
dest.parent.mkdir(parents=True, exist_ok=True)
sections = (base/'story.txt').read_text('utf-8').strip().split('\n\n')
names = [s.splitlines()[0] for s in sections]
def doc(title, contents):
    return f'''<?xml version="1.0" encoding="utf-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="zh-Hans" lang="zh-Hans"><head><title>{title}</title><link rel="stylesheet" href="style.css" type="text/css"/></head><body>{contents}</body></html>'''
with ZipFile(dest,'w') as z:
    def put(name, value, store=False):
        z.writestr(ZipInfo(name,(2026,12,13,0,0,0)),value,compress_type=ZIP_STORED if store else ZIP_DEFLATED)
    put('mimetype','application/epub+zip',True)
    put('META-INF/container.xml','<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="OPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')
    items=''.join(f'<item id="c{i}" href="c{i}.xhtml" media-type="application/xhtml+xml"/>' for i in range(4))
    spine=''.join(f'<itemref idref="c{i}"/>' for i in range(4))
    put('OPS/book.opf',f'''<?xml version="1.0" encoding="UTF-8"?>
<package version="3.0" unique-identifier="bookid" xmlns="http://www.idpf.org/2007/opf">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="bookid">urn:uuid:ee85499d-8e44-481c-993c-f6084b176cca</dc:identifier>
<dc:title>北岬来信</dc:title><dc:language>zh-Hans</dc:language><dc:creator>Litz 短篇</dc:creator><meta property="dcterms:modified">2026-12-13T00:00:00Z</meta></metadata>
<manifest><item id="nav" properties="nav" href="nav.xhtml" media-type="application/xhtml+xml"/><item id="css" href="style.css" media-type="text/css"/><item id="cover" properties="cover-image" href="cover.png" media-type="image/png"/>{items}</manifest><spine>{spine}</spine></package>''')
    toc=''.join(f'<li><a href="c{i}.xhtml">{t}</a></li>'for i,t in enumerate(names))
    put('OPS/nav.xhtml',doc('目录',f'<nav epub:type="toc"><ol>{toc}</ol></nav>'))
    put('OPS/cover.png',(base/'cover.png').read_bytes(),True)
    put('OPS/style.css','body{font-family:serif;line-height:1.85;font-size:1.15em}h2{color:#1e5953}p{text-indent:2em}figure{float:right;width:34%;margin:0 0 .6em 1em}img{width:100%}figcaption{font-size:0.62em;text-align:center}aside{font-size:0.85em}a{color:#185762}')
    for i,s in enumerate(sections):
        html=f'<h2 id="chapter">{names[i]}</h2>'
        if i==0:
            html+='<figure><img src="cover.png" alt="北岬灯塔与邮船"/><figcaption>北岬，清晨</figcaption></figure>'
        for row in s.splitlines()[1:]:
            para=escape(row)
            if i==0:para=para.replace("日戳",'日戳<a epub:type="noteref" href="#stamp" id="ref"><sup>〔一〕</sup></a>')
            html+=f'<p>{para}</p>'
        if i==0:html+='<aside epub:type="footnote" id="stamp">日戳是邮政部门加盖的戳记，通常标明收寄地点及日期。<a href="#ref">返回</a></aside>'
        if i==3:html+='<hr/><p><a href="c0.xhtml#chapter">回到开篇</a></p>'
        put(f'OPS/c{i}.xhtml',doc(names[i],html))
print(dest)

#!/usr/bin/env python3
"""Build self-contained GitHub README SVGs. Python 3.9+, standard library only."""
from argparse import ArgumentParser
from base64 import b64encode
from html import escape
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
COVER = ROOT / 'cover'
W = 1200
FONT = 'system-ui,-apple-system,BlinkMacSystemFont,Segoe UI,sans-serif'
MONO = 'ui-monospace,SFMono-Regular,Consolas,Liberation Mono,monospace'


def svg(height, title, description, content, defs=''):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" '
            f'viewBox="0 0 {W} {height}" width="{W}" height="{height}" role="img" aria-labelledby="title desc">\n'
            f'<title id="title">{escape(title)}</title><desc id="desc">{escape(description)}</desc>\n'
            f'<defs>{defs}</defs>\n{content}\n</svg>\n')


def text(x, y, value, size=22, color='#eee8fa', weight=400, anchor='start', font=FONT):
    return (f'<text x="{x}" y="{y}" fill="{color}" font-family="{font}" font-size="{size}" '
            f'font-weight="{weight}" text-anchor="{anchor}">{escape(value)}</text>')


def frame(height):
    return f'<rect x="1" y="1" width="1198" height="{height-2}" rx="23" fill="#101019" stroke="#483650" stroke-width="2"/>'


def reduced_motion():
    return '<style>@media (prefers-reduced-motion: reduce){.motion{display:none}}</style>'


def image_uri(path):
    data = path.read_bytes()
    if data.startswith(b'\x89PNG\r\n\x1a\n'):
        mime = 'image/png'
    elif data.startswith(b'\xff\xd8\xff'):
        mime = 'image/jpeg'
    elif data[:4] == b'RIFF' and data[8:12] == b'WEBP':
        mime = 'image/webp'
    else:
        raise ValueError('Cover must be a PNG, JPEG or WebP raster image.')
    if len(data) > 5 * 1024**2:
        raise ValueError('Cover exceeds 5 MiB. Resize or compress it first (1200x400 or 2400x800 recommended).')
    if len(data) > 1024**2:
        print('Note: cover exceeds 1 MiB; compress it for a lighter README.', file=sys.stderr)
    return f'data:{mime};base64,{b64encode(data).decode("ascii")}'


def header(path=None, fit='contain'):
    h = 400
    defs = ('''<radialGradient id="bg"><stop stop-color="#382246"/><stop offset="1" stop-color="#101019"/></radialGradient>
<linearGradient id="edge"><stop stop-color="#ad6ae4"/><stop offset=".48" stop-color="#f2cbff"/><stop offset="1" stop-color="#ad4a80"/></linearGradient>
<clipPath id="cover"><rect x="7" y="7" width="1186" height="386" rx="18"/></clipPath>
<path id="track" d="M27 4H1173Q1196 4 1196 27V373Q1196 396 1173 396H27Q4 396 4 373V27Q4 4 27 4Z" pathLength="1000"/>
''' + reduced_motion())
    b = [frame(h), '<rect x="7" y="7" width="1186" height="386" rx="18" fill="url(#bg)"/>']
    if path:
        uri = image_uri(path)
        aspect = 'slice' if fit == 'cover' else 'meet'
        b.append(f'<image x="7" y="7" width="1186" height="386" clip-path="url(#cover)" preserveAspectRatio="xMidYMid {aspect}" xlink:href="{uri}"/>')
    else:
        b.extend(['<g fill="none" stroke="#a47ad1" opacity=".24"><circle cx="600" cy="190" r="154"/><circle cx="600" cy="190" r="135" stroke-dasharray="2 9"/><path d="M100 200H305L360 145H440M760 145H840L895 200H1100M100 200L180 260H340M1100 200L1020 260H860"/></g>',
                  text(600, 112, 'LOCAL-FIRST / TOR-NATIVE', 16, '#b89bd7', 500, 'middle', MONO),
                  text(600, 207, 'Onionall Brawler', 62, '#f6e9ff', 750, 'middle'),
                  text(600, 254, 'Discover. Crawl. Index. Research.', 24, '#d5b9ed', 400, 'middle'),
                  text(600, 336, 'RESEARCH SYSTEMS  /  COVER PLACEHOLDER', 13, '#8c789f', 500, 'middle', MONO)])
    b.append('<use xlink:href="#track" fill="none" stroke="#69517e" stroke-width="2"/>')
    # Three aligned moving dashes: soft tail, body and narrow bright core.
    # pathLength keeps the animation independent of physical perimeter length.
    for length, width, opacity, offset in [(150, 8, '.12', 0), (116, 4, '.6', -18), (76, 2.4, '1', -36)]:
        b.append(f'<use class="motion" xlink:href="#track" fill="none" stroke="url(#edge)" stroke-width="{width}" '
                 f'stroke-linecap="round" opacity="{opacity}" stroke-dasharray="{length} {1000-length}" stroke-dashoffset="{offset}">'
                 f'<animate attributeName="stroke-dashoffset" from="{offset}" to="{offset-1000}" dur="9s" repeatCount="indefinite"/></use>')
    return svg(h, 'Onionall Brawler — cover', 'Cover with a smooth violet light segment travelling around the frame.', '\n'.join(b), defs)


def architecture():
    h = 528
    defs = ('''<linearGradient id="node" x2="0" y2="1"><stop stop-color="#2a2039"/><stop offset="1" stop-color="#191723"/></linearGradient>
<pattern id="grid" width="22" height="22" patternUnits="userSpaceOnUse"><circle cx="1" cy="1" r=".8" fill="#4b3a5b"/></pattern>
<marker id="arrow" markerWidth="6" markerHeight="6" refX="5" refY="3" orient="auto-start-reverse"><path d="M0 0L6 3L0 6Z" fill="#b59bd1"/></marker>
''' + reduced_motion())
    b = [frame(h), '<rect x="15" y="15" width="1170" height="498" rx="17" fill="url(#grid)" opacity=".5"/>',
         text(34, 33, '02 / SYSTEM DESIGN', 13, '#a68ac9', 500, font=MONO),
         text(34, 69, 'Under the surface.', 32, weight=700),
         text(1166, 33, 'LOCAL RUNTIME', 13, '#a68ac9', 500, 'end', MONO)]
    nodes = {
        'cli': (465, 40, 270, 72, 'Onionall CLI', 'Research / local control'),
        'execution': (465, 160, 270, 78, 'Crawl execution', 'Approval / admission / worker'),
        'frontier': (878, 160, 278, 78, 'URLFrontier', 'RocksDB / quota / scheduling'),
        'storm': (465, 310, 270, 78, 'StormCrawler', 'Fetcher / parser / status'),
        'tor': (44, 310, 278, 78, 'Tor gateway', 'TorProtocol / SOCKS5 / Tor'),
        'archive': (878, 310, 278, 78, 'Archive & Research', 'H2 / content-addressed blobs'),
        'rust': (878, 435, 278, 66, 'Rust content engine', 'Java FFM / readable rendering'),
    }
    # Coordinates are derived from node bounds; labels describe ownership/data flow.
    def center(k):
        x,y,w,h,*_=nodes[k]; return x+w/2,y+h/2
    def top(k):
        x,y,w,h,*_=nodes[k]; return x+w/2,y
    def bottom(k):
        x,y,w,h,*_=nodes[k]; return x+w/2,y+h
    def left(k):
        x,y,w,h,*_=nodes[k]; return x,y+h/2
    def right(k):
        x,y,w,h,*_=nodes[k]; return x+w,y+h/2
    def xy(p): return f'{p[0]:g} {p[1]:g}'
    def edge(points, label, lx, ly, both=False, animate=False):
        d='M'+' L'.join(xy(p) for p in points)
        start=' marker-start="url(#arrow)"' if both else ''
        b.append(f'<path d="{d}" fill="none" stroke="#9273b4" stroke-width="2" marker-end="url(#arrow)"{start}/>')
        if animate:
            b.append(f'<path class="motion" d="{d}" pathLength="100" fill="none" stroke="#e3c5ff" stroke-width="2.5" stroke-linecap="round" stroke-dasharray="18 82"><animate attributeName="stroke-dashoffset" from="100" to="0" dur="3.6s" repeatCount="indefinite"/></path>')
        b.append(text(lx,ly,label,15,'#c3a9db',400,'middle'))
    edge([bottom('cli'),top('execution')],'plan / approve',676,140,animate=True)
    edge([right('execution'),left('frontier')],'reserve / read',806,188,True,True)
    edge([bottom('execution'),top('storm')],'launch',555,278,animate=True)
    # Server leases and worker status are separate from archive persistence.
    fx,fy=bottom('frontier'); sx,sy=top('storm')
    edge([(fx,fy),(fx,270),(sx+112,270),(sx+112,sy)],'lease / status',859,260,True,True)
    edge([left('storm'),right('tor')],'bounded fetch',393,338,True,True)
    edge([right('storm'),left('archive')],'snapshots',806,338,False,True)
    edge([bottom('archive'),top('rust')],'render',1067,416,False,False)
    for x,y,w,hh,name,sub in nodes.values():
        b.append(f'<rect x="{x}" y="{y}" width="{w}" height="{hh}" rx="13" fill="url(#node)" stroke="#664f80" stroke-width="1.4"/>')
        b.append(text(x+w/2,y+hh/2-4,name,23,weight=650,anchor='middle'))
        b.append(text(x+w/2,y+hh/2+20,sub,15,'#b7a2cd',400,'middle'))
    b.append(text(44,472,'Ownership and data flow (simplified)',19,'#cab8df',500))
    b.append(text(44,495,'Local CLI reads archive data; Frontier owns scheduling.',15,'#91849f'))
    return svg(h,'Under the surface — architecture','CLI controls approved crawl execution, which reserves with Frontier and launches StormCrawler. Storm exchanges leases and statuses with Frontier, fetches via Tor, and archives snapshots. Archive and Research use Rust rendering.', '\n'.join(b),defs)


TERMINAL_COMMANDS = (
    ('# Prepare the runtime', 'comment'),
    ('./onionall build --images', 'command'),
    ('./onionall test', 'command'),
    ('# Configure a private bridge file before up', 'comment'),
    ('./onionall up', 'command'),
    ('./onionall status', 'command'),
)


def terminal():
    h=368
    defs='''<linearGradient id="titlebar" x2="1" y2="0"><stop stop-color="#282033"/><stop offset="1" stop-color="#1c1928"/></linearGradient>''' + reduced_motion()
    b=[frame(h), '<rect x="2" y="2" width="1196" height="62" rx="21" fill="url(#titlebar)"/><path d="M2 45H1198V64H2Z" fill="url(#titlebar)"/><path d="M2 64H1198" stroke="#4b3959"/>']
    for x,c in zip((32,56,80),('#f07780','#e8bc68','#81c89c')):
        b.append(f'<circle cx="{x}" cy="32" r="7" fill="{c}"/>')
    b.extend([text(600,39,'onionall — bash',18,'#c6b2db',500,'middle',MONO),
              text(1166,39,'COMMAND PREVIEW',13,'#ac91c8',400,'end',MONO),
              text(32,105,'Research starts here.',29,weight=650)])
    for i,(line,kind) in enumerate(TERMINAL_COMMANDS):
        y=140+i*31
        if kind=='comment': b.append(text(33,y,line,18,'#a398b3',400,font=MONO))
        else:
            b.append(text(33,y,'›',22,'#bf85ef',650,font=MONO))
            b.append(text(59,y,line,21,'#e3cdf9',400,font=MONO))
    b.append('<rect class="motion" x="34" y="326" width="12" height="21" rx="2" fill="#c58cf2"><animate attributeName="opacity" values="1;.22;1" dur="1.8s" repeatCount="indefinite"/></rect>')
    b.append(text(1166,342,'ILLUSTRATIVE / NO LIVE OUTPUT',12,'#9d8aaf',400,'end',MONO))
    return svg(h,'Research starts here — terminal','Illustrative terminal window with build, test, up and status commands; configure bridges before starting. Copy commands from the README text.', '\n'.join(b),defs)


def write_svg(name, content):
    ET.fromstring(content)  # fail before writing an invalid XML file
    output=ROOT/name
    with output.open('w', encoding='utf-8', newline='\n') as stream:
        stream.write(content)
    print(f'{output.name}: {output.stat().st_size:,} bytes')


def main():
    p=ArgumentParser(description=__doc__)
    p.add_argument('--cover', type=Path, help='PNG/JPEG/WebP path (default: a single image under cover/)')
    p.add_argument('--fit', choices=('contain','cover'), default='contain', help='contain preserves the whole image; cover crops to the frame')
    p.add_argument('--placeholder', action='store_true', help='generate the default cover instead of reading an image')
    p.add_argument('--header-only', action='store_true', help='leave the other two SVGs untouched')
    args=p.parse_args()
    path=args.cover
    if args.placeholder and path:
        p.error('--placeholder and --cover are mutually exclusive')
    if not args.placeholder and path is None:
        candidates=sorted(f for f in COVER.iterdir() if f.is_file() and f.suffix.lower() in ('.png','.jpg','.jpeg','.webp'))
        if len(candidates)>1: p.error('Multiple cover images found; choose one with --cover.')
        if candidates: path=candidates[0]
    try:
        write_svg('header.svg',header(path,args.fit))
        if not args.header_only:
            write_svg('architecture.svg',architecture())
            write_svg('terminal.svg',terminal())
    except (OSError, ValueError, ET.ParseError) as exc:
        p.exit(1,f'Error: {exc}\n')


if __name__=='__main__':
    main()

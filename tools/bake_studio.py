"""Bake Music Studio's linear-filtered superellipse masks and outline icons (stdlib only)."""
import json
import math
from pathlib import Path
import struct
import zlib
from xml.etree import ElementTree

ASSETS = Path(__file__).resolve().parents[1] / 'src/main/resources/assets/emotecraft_music'
ROOT = ASSETS / 'textures/gui/sprites/material'
SCALE = 4


def png(name, w, h, pixel):
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data))
    rows = bytearray()
    for y in range(h * SCALE):
        rows.append(0)
        for x in range(w * SCALE):
            rows.extend(pixel((x + .5) / SCALE, (y + .5) / SCALE))
    data = b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', w*SCALE, h*SCALE, 8, 6, 0, 0, 0))
    (ROOT / (name + '.png')).write_bytes(data + chunk(b'IDAT', zlib.compress(rows, 9)) + chunk(b'IEND', b''))


def coverage(distance):
    return min(1, max(0, .5 - distance * SCALE))


def rounded_distance(x, y, w, h, r):
    dx, dy = abs(x - w / 2) - w / 2 + r, abs(y - h / 2) - h / 2 + r
    return (max(0, dx)**3.6 + max(0, dy)**3.6)**(1/3.6) + min(max(dx, dy), 0) - r


def tile(name, color, radius, border=None, size=None, side=None):
    edge = math.ceil(radius + 2)
    w, h = size or (max(24, 2 * edge + 4), max(24, 2 * edge + 4))
    def pixel(x, y):
        sx = min(x, w / 2) if side == 'left' else max(x, w / 2) if side == 'right' else x
        d = rounded_distance(sx, y, w, h, radius) + .65
        outer = coverage(d)
        inside = coverage(d + 1) if border else outer
        border_a = (outer - inside) * (border[3] if border else 0)
        fill_a = inside * color[3]
        alpha = fill_a + border_a
        return (*[round((color[i] * fill_a + (border[i] if border else 0) * border_a) / alpha) if alpha else 0 for i in range(3)], round(alpha))
    png(name, w, h, pixel)
    bx, by = min(edge, w//2-1), min(edge, h//2-1)
    info = {'gui': {'scaling': {'type': 'nine_slice', 'width': w, 'height': h, 'border': {'left': bx, 'right': bx, 'top': by, 'bottom': by}, 'stretch_inner': True}}}
    (ROOT / (name + '.png.mcmeta')).write_text(json.dumps(info, separators=(',', ':'))+'\n', encoding='utf-8')


def window_shadow():
    padding, radius = 14, 22
    cap = padding + radius + 2
    size = 2 * cap + 4
    span = size - 2 * padding
    def pixel(x, y):
        d = rounded_distance(x - padding, y - padding, span, span, radius)
        tail = min(1, max(0, (padding - d) / 5))
        inside = coverage(rounded_distance(x - padding, y - padding + 4, span, span, radius) + .65)
        alpha = 80 * math.exp(-.5 * (max(0, d) / 5.0)**2) * tail * (1 - inside)
        return 26, 20, 24, round(alpha)
    png('window_shadow', size, size, pixel)
    info = {'gui': {'scaling': {'type': 'nine_slice', 'width': size, 'height': size,
            'border': cap, 'stretch_inner': True}}}
    (ROOT / 'window_shadow.png.mcmeta').write_text(json.dumps(info, separators=(',', ':'))+'\n', encoding='utf-8')


def segment_distance(x, y, a, b):
    dx, dy = b[0] - a[0], b[1] - a[1]
    t = min(1, max(0, ((x - a[0]) * dx + (y - a[1]) * dy) / (dx * dx + dy * dy)))
    return math.hypot(x - a[0] - dx * t, y - a[1] - dy * t)


def icon(name, lines=(), rings=(), dots=(), color=(85, 81, 86), stroke=.8):
    def pixel(x, y):
        d = min([100] + [segment_distance(x, y, a, b)-stroke for line in lines for a, b in zip(line, line[1:])]
                + [abs(math.hypot(x-cx,y-cy)-r)-stroke for cx,cy,r in rings]
                + [math.hypot(x-cx,y-cy)-r for cx,cy,r in dots])
        return *color, round(255*coverage(d))
    png(name, 24, 24, pixel)


def studio_sidebar_icons():
    # The GUI atlas uses white coverage masks so Java can tint icons by state.
    # The SVGs use only round strokes, polylines, lines and solid circles.
    for source in sorted((ASSETS / 'studio_sidebar').glob('*.svg')):
        svg = ElementTree.parse(source).getroot()
        _, _, width, height = map(int, svg.attrib['viewBox'].split())
        radius = float(svg.attrib['stroke-width']) / 2
        lines, dots = [], []
        for shape in svg:
            kind = shape.tag.split('}')[-1]
            a = shape.attrib
            if kind == 'polyline':
                lines.append([tuple(map(float, p.split(','))) for p in a['points'].split()])
            elif kind == 'line':
                lines.append([(float(a['x1']), float(a['y1'])), (float(a['x2']), float(a['y2']))])
            elif kind == 'circle' and a.get('fill') == 'currentColor' and a.get('stroke') == 'none':
                dots.append(tuple(float(a[key]) for key in ('cx', 'cy', 'r')))
            else:
                raise ValueError(f'{source}: unsupported SVG shape {kind}')
        segments = [pair for line in lines for pair in zip(line, line[1:])]

        def pixel(x, y):
            distance = min([segment_distance(x, y, a, b) - radius for a, b in segments]
                           + [math.hypot(x - cx, y - cy) - r for cx, cy, r in dots])
            return 255, 255, 255, round(255 * coverage(distance))

        png('rail_' + source.stem, width, height, pixel)


def studio_delete():
    svg = ElementTree.parse(ASSETS / 'studio_delete.svg').getroot()
    _, _, width, height = map(int, svg.attrib['viewBox'].split())
    color = tuple(bytes.fromhex(svg.attrib['stroke'].removeprefix('#')))
    radius = float(svg.attrib['stroke-width']) / 2
    lines = [[tuple(map(float, point.split(','))) for point in element.attrib['points'].split()]
             for element in svg]
    segments = [segment for line in lines for segment in zip(line, line[1:])]

    def pixel(x, y):
        distance = min(segment_distance(x, y, a, b) for a, b in segments) - radius
        return *color, round(255 * coverage(distance))

    png('delete', width, height, pixel)


def studio_logo():
    # Rasterize the SVG's solid polygons in paint order for Minecraft's PNG atlas.
    svg = ElementTree.parse(ASSETS / 'studio_logo.svg').getroot()
    _, _, width, height = map(int, svg.attrib['viewBox'].split())
    layers = []
    for polygon in svg:
        color = tuple(bytes.fromhex(polygon.attrib['fill'].removeprefix('#')))
        points = [tuple(map(float, point.split(','))) for point in polygon.attrib['points'].split()]
        layers.append((color, tuple(zip(points, points[1:] + points[:1]))))
    layers.reverse()

    def sample(x, y):
        for color, edges in layers:
            crossings = sum(
                (ay > y) != (by > y) and x < ax + (y - ay) * (bx - ax) / (by - ay)
                for (ax, ay), (bx, by) in edges
            )
            if crossings % 2:
                return color
        return None

    def pixel(x, y):
        step = .25 / SCALE
        colors = [sample(x + dx, y + dy) for dx in (-step, step) for dy in (-step, step)]
        covered = [color for color in colors if color is not None]
        if not covered:
            return 0, 0, 0, 0
        rgb = tuple(round(sum(channel) / len(covered)) for channel in zip(*covered))
        return *rgb, round(255 * len(covered) / len(colors))

    png('studio_logo', width, height, pixel)


window_shadow()
tile('panel', (252, 252, 252, 255), 22)
tile('sidebar', (245, 240, 244, 203), 21, side='left')
tile('pane', (252, 252, 252, 255), 22, side='right')
tile('player', (240, 238, 240, 255), 9)
tile('tooltip', (49, 41, 48, 255), 6)
tile('row', (98, 73, 89, 8), 6)
tile('nav_selected', (175, 45, 78, 24), 7)
tile('segment_selected', (255, 255, 255, 255), 7, (134, 118, 128, 39))
tile('search_history_popover', (252, 251, 252, 255), 11, (134, 118, 128, 80))
tile('search_history_block', (255, 255, 255, 255), 4)
tile('outline', (114, 94, 105, 15), 6, (120, 100, 111, 29))
tile('disabled', (110, 91, 103, 9), 6)
tile('action', (186, 38, 73, 255), 6)
tile('search', (113, 96, 108, 13), 7)
tile('search_focus', (113, 96, 108, 13), 7, (190, 48, 79, 190))
tile('emphasis', (62, 30, 47, 26), 6)
tile('focus_ring', (0, 0, 0, 0), 7, (185, 47, 80, 230))
tile('badge', (156, 43, 76, 22), 6)
tile('artwork', (233, 224, 230, 255), 10)
tile('group', (111, 83, 102, 14), 9)
tile('hud_progress', (255, 255, 255, 255), 2, size=(12, 4))
tile('slider_track', (90, 77, 86, 53), 2, size=(14, 6))
tile('slider_fill', (175, 52, 83, 255), 2, size=(14, 6))
tile('slider_knob', (255, 255, 255, 255), 5, (121, 103, 114, 110), size=(14, 14))
tile('voice_knob', (255, 255, 255, 255), 5, (96, 96, 96, 150), size=(14, 14))
icon('voice_sending_dot', dots=[(12,12,11.5)], color=(255,255,255))
icon('voice_mic', [[(9,7),(9,11),(10,13),(12,14),(14,13),(15,11),(15,7),(14,5),(12,4),(10,5),(9,7)],
                  [(6.5,11),(7,14),(9,16.5),(12,17.5),(15,16.5),(17,14),(17.5,11)],
                  [(12,17.5),(12,21)], [(9,21),(15,21)]], color=(255,255,255), stroke=1)
icon('voice_speaker', [[(4,9),(8,9),(12,5.5),(12,18.5),(8,15),(4,15),(4,9)],
                      [(15.5,8.5),(17,10),(17.5,12),(17,14),(15.5,15.5)],
                      [(18,6),(20,8.5),(21,12),(20,15.5),(18,18)]], color=(255,255,255), stroke=1)
icon('dot', dots=[(12,12,10)], color=(181,50,85))
icon('nav_expand', [[(5,9),(12,16),(19,9)]], color=(255,255,255), stroke=1.6)
icon('nav_collapse', [[(5,15),(12,8),(19,15)]], color=(255,255,255), stroke=1.6)
icon('nav_check', [[(4,12),(10,18),(20,7)]], color=(255,255,255), stroke=1.6)
icon('note', [[(10,16),(10,7),(18,5),(18,14)]], dots=[(8,17,2.5),(16,15,2.5)])
studio_delete()
icon('close', [[(8,8),(16,16)],[(8,16),(16,8)]])
icon('previous', [[(14,6),(8,12),(14,18)]])
icon('next', [[(10,6),(16,12),(10,18)]])
icon('previous_disabled', [[(14,6),(8,12),(14,18)]], color=(148,143,148))
icon('next_disabled', [[(10,6),(16,12),(10,18)]], color=(148,143,148))
icon('play', [[(9,6),(18,12),(9,18),(9,6)]])
icon('search_icon', [[(14,14),(19,19)]], [(10.5,10.5,5)])
icon('local', [[(4,8),(10,8),(12,10),(20,10),(20,18),(4,18),(4,8)]])
icon('link', [[(9,15),(6,17),(3,14),(3,11),(8,6),(11,6),(13,8)],[(11,16),(13,18),(16,18),(21,13),(21,10),(18,7),(15,9)],[(8,15),(16,9)]])
icon('history', [[(12,7),(12,12),(15,14)]], [(12,12,8)])
icon('queue', [[(9,y),(19,y)] for y in (7,12,17)], dots=[(5,y,1) for y in (7,12,17)])
globe_lines = [[(4,12),(20,12)],[(12,4),(9,9),(9,15),(12,20)],[(12,4),(15,9),(15,15),(12,20)]]
icon('online', globe_lines, [(12,12,8)])
icon('nav_globe', globe_lines, [(12,12,8)], color=(255,255,255), stroke=1)
icon('account', [[(5,19),(6,16),(9,14),(15,14),(18,16),(19,19)]], [(12,8,3.2)])
icon('charts', [[(6,17),(6,12)],[(12,17),(12,6)],[(18,17),(18,9)]])
icon('volume', [[(4,10),(7,10),(11,6),(11,18),(7,14),(4,14),(4,10)],[(14,9),(16,12),(14,15)],[(17,6),(20,12),(17,18)]])
icon('warning', [[(12,4),(21,20),(3,20),(12,4)],[(12,9),(12,13)]], dots=[(12,16,0.9)], color=(164,88,14))

icon('note_accent', [[(10,16),(10,7),(18,5),(18,14)]], dots=[(8,17,2.5),(16,15,2.5)], color=(169,49,82))
icon('stop', [[(7,7),(17,7),(17,17),(7,17),(7,7)]])


studio_logo()
studio_sidebar_icons()

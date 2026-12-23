# Test video only: gives the picture track of an .mp4 (moov at the end) two edits instead of one: frames 6 to 9 s left out
# and the start a little inside the file. Android reads such a file by its raw times, players and FFmpeg by the edits.
import struct, sys
src, dst, start, a, b = sys.argv[1], sys.argv[2], float(sys.argv[3]), float(sys.argv[4]), float(sys.argv[5])
d = bytearray(open(src, 'rb').read())
def kids(s, e):
    while s + 8 <= e:
        n, t = struct.unpack('>I4s', d[s:s+8]); yield s, n, t.decode('latin1'); s += n
moov = next(x for x in kids(0, len(d)) if x[2] == 'moov')
mvts = next(struct.unpack('>I', d[s+20:s+24])[0] for s, n, t in kids(moov[0]+8, len(d)) if t == 'mvhd')
trak = next(x for x in kids(moov[0]+8, len(d)) if x[2] == 'trak')
edts = next(x for x in kids(trak[0]+8, trak[0]+trak[1]) if x[2] == 'edts')
mdia = next(x for x in kids(trak[0]+8, trak[0]+trak[1]) if x[2] == 'mdia')
mdts = next(struct.unpack('>I', d[s+20:s+24])[0] for s, n, t in kids(mdia[0]+8, mdia[0]+mdia[1]) if t == 'mdhd')
elst = edts[0] + 8; cts = struct.unpack('>i', d[elst+20:elst+24])[0]; total = struct.unpack('>I', d[elst+16:elst+20])[0] / mvts
rows = [(a - start, start), (total - b, b)]
body = b''.join(struct.pack('>IiI', round(l * mvts), round(m * mdts) + cts, 65536) for l, m in rows)
new = struct.pack('>I4sI4sII', 8 + 16 + len(body), b'edts', 16 + len(body), b'elst', 0, len(rows)) + body
grow = len(new) - edts[1]
d[edts[0]:edts[0]+edts[1]] = new
first = next(x for x in kids(0, len(d)) if x[2] == 'moov')[0] < d.find(b'mdat')
for s in (moov[0], trak[0]): struct.pack_into('>I', d, s, struct.unpack('>I', d[s:s+4])[0] + grow)
def deep(s, e):
    for q, n, t in kids(s, e):
        if t in ('trak', 'mdia', 'minf', 'stbl'): yield from deep(q + 8, q + n)
        else: yield q, n, t
if first:   # the data lies behind the table: its places move by as much as the table grew
    for q, n, t in list(deep(moov[0] + 8, moov[0] + moov[1] + grow)):
        if t == 'stco':
            for i in range(struct.unpack('>I', d[q+12:q+16])[0]): struct.pack_into('>I', d, q+16+4*i, struct.unpack('>I', d[q+16+4*i:q+20+4*i])[0] + grow)
open(dst, 'wb').write(d); print(rows, 'of', total)

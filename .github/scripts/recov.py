# Test video only: moves the keyframe marks of an .mp4 (all but the first) N frames forward, in place. A jump then lands N
# frames before the first picture that can really be read, and FFmpeg, players and chips hold those N frames back: a film on
# the OnePlus 10T behaved like this (3.26: every jump came 167 ms = 5 frames late, a full read did not).
import struct, sys
d = bytearray(open(sys.argv[1], 'rb').read()); n = int(sys.argv[3]); p = d.find(b'stss'); c = struct.unpack('>I', d[p+8:p+12])[0]
for i in range(1, c):
    o = p + 12 + 4 * i; struct.pack_into('>I', d, o, struct.unpack('>I', d[o:o+4])[0] - n)
open(sys.argv[2], 'wb').write(d); print('keyframe marks moved:', c - 1)

"""Throwaway research tool for FolkiDevv/Crown#76: schema-less dump of a protobuf (a tombstone from
ApplicationExitInfo.getTraceInputStream). Prints one line per scalar: field path, then value; nested messages are
guessed by trying to parse length-delimited fields. Usage: python3 pbdump.py <file> [max string length]"""
import sys


def varint(b, i):
    r = s = 0
    while True:
        c = b[i]
        i += 1
        r |= (c & 0x7F) << s
        s += 7
        if c < 0x80:
            return r, i


def parse(b):
    i, out = 0, []
    while i < len(b):
        key, i = varint(b, i)
        f, t = key >> 3, key & 7
        if f == 0:
            raise ValueError
        if t == 0:
            v, i = varint(b, i)
        elif t == 1:
            v, i = int.from_bytes(b[i:i + 8], "little"), i + 8
        elif t == 5:
            v, i = int.from_bytes(b[i:i + 4], "little"), i + 4
        elif t == 2:
            n, i = varint(b, i)
            v, i = b[i:i + n], i + n
            if i > len(b):
                raise ValueError
        else:
            raise ValueError
        out.append((f, t, v))
    return out


def dump(b, path, limit):
    for f, t, v in parse(b):
        p = f"{path}.{f}"
        if t != 2:
            print(p, hex(v) if v > 0xFFFF else v)
            continue
        try:
            text = v.decode("utf-8")
            if text.isprintable() or "\n" in text:
                print(p, repr(text[:limit]))
                continue
        except UnicodeDecodeError:
            pass
        try:
            parse(v)
            dump(v, p, limit)
        except (ValueError, IndexError):
            print(p, f"<{len(v)} bytes>")


dump(open(sys.argv[1], "rb").read(), "", int(sys.argv[2]) if len(sys.argv) > 2 else 200)

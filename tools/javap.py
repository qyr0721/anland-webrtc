import sys, zipfile, struct

def parse(cf):
    b = cf
    p = 8
    cpcount = struct.unpack_from(">H", b, p)[0]; p += 2
    cp = [None] * cpcount
    i = 1
    while i < cpcount:
        tag = b[p]; p += 1
        if tag == 1:
            n = struct.unpack_from(">H", b, p)[0]; p += 2
            cp[i] = b[p:p+n].decode("utf-8", "replace"); p += n
        elif tag in (3, 4):
            p += 4
        elif tag in (5, 6):
            p += 8; i += 1
        elif tag in (7, 8, 16, 19, 20):
            p += 2
        elif tag in (9, 10, 11, 12, 17, 18):
            p += 4
        elif tag == 15:
            p += 3
        i += 1
    p += 6  # access, this, super
    ic = struct.unpack_from(">H", b, p)[0]; p += 2
    for _ in range(ic):
        p += 2
    def skip_attrs(p):
        n = struct.unpack_from(">H", b, p)[0]; p += 2
        for _ in range(n):
            p += 2
            ln = struct.unpack_from(">I", b, p)[0]; p += 4 + ln
        return p
    fc = struct.unpack_from(">H", b, p)[0]; p += 2
    for _ in range(fc):
        p += 6
        p = skip_attrs(p)
    mc = struct.unpack_from(">H", b, p)[0]; p += 2
    out = []
    for _ in range(mc):
        acc, ni, di = struct.unpack_from(">HHH", b, p); p += 6
        out.append((acc, cp[ni], cp[di]))
        p = skip_attrs(p)
    return out

z = zipfile.ZipFile(sys.argv[1])
target = sys.argv[2]
for name in z.namelist():
    if name.endswith(".class") and name.split("/")[-1].split(".")[0] == target:
        data = z.read(name)
        print("###", name)
        for acc, n, d in parse(data):
            if acc & 0x0001 or acc & 0x0004:  # public or protected
                vis = "public" if acc & 1 else "protected"
                st = " static" if acc & 8 else ""
                print(f"{vis}{st} {n}{d}")

import io, sys, struct, zipfile

def walk(cf):
    p = 8
    cpcount = struct.unpack_from(">H", cf, p)[0]; p += 2
    cp = [None] * cpcount
    i = 1
    while i < cpcount:
        tag = cf[p]; p += 1
        if tag == 1:
            n = struct.unpack_from(">H", cf, p)[0]; p += 2
            cp[i] = cf[p:p+n].decode("utf-8", "replace"); p += n
        elif tag in (3, 4): p += 4
        elif tag in (5, 6): p += 8; i += 1
        elif tag in (7, 8, 16, 19, 20): p += 2
        elif tag in (9, 10, 11, 12, 17, 18): p += 4
        elif tag == 15: p += 3
        i += 1
    access = struct.unpack_from(">H", cf, p)[0]; p += 2
    p += 4
    ic = struct.unpack_from(">H", cf, p)[0]; p += 2
    ifaces = []
    for _ in range(ic):
        idx = struct.unpack_from(">H", cf, p)[0]; p += 2
        ifaces.append(cp[idx])
    def skip_attrs(pp):
        n = struct.unpack_from(">H", cf, pp)[0]; pp += 2
        for _ in range(n):
            pp += 2
            ln = struct.unpack_from(">I", cf, pp)[0]; pp += 4 + ln
        return pp
    fields = []
    fc = struct.unpack_from(">H", cf, p)[0]; p += 2
    for _ in range(fc):
        fa, ni, di = struct.unpack_from(">HHH", cf, p); p += 6
        # skip ConstantValue attribute value if present
        n = struct.unpack_from(">H", cf, p)[0]; p += 2
        val = None
        for _ in range(n):
            an = struct.unpack_from(">H", cf, p)[0]; p += 2
            ln = struct.unpack_from(">I", cf, p)[0]; p += 4
            body = cf[p:p+ln]; p += ln
            if cp[an] == "ConstantValue" and ln == 2:
                ci = struct.unpack_from(">H", body, 0)[0]
                if ci < len(cp):
                    val = cp[ci]
        fields.append((fa, cp[ni], cp[di], val))
    return access, ifaces, fields

z = zipfile.ZipFile(sys.argv[1])
want = sys.argv[2:]
for name in z.namelist():
    if not name.endswith(".class"):
        continue
    simple = name.split("/")[-1].split(".")[0]
    if simple not in want:
        continue
    access, ifaces, fields = walk(z.read(name))
    kind = "interface" if access & 0x0200 else ("enum" if access & 0x4000 else "class")
    print("###", name, kind, "implements=" + ",".join(ifaces))
    for fa, fn, fd, val in fields:
        if fa & 0x0001:
            print("   field", fn, fd, "=" + val if val else "")

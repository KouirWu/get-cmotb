"""Minimal, read-only PE survey for SDK forensics (stdlib only).

Usage: python pe_survey.py <file> [--exports] [--imports] [--strings REGEX]
Prints machine, subsystem, timestamp, exported function names, imported DLLs.
"""
import struct, sys, re, datetime

def u16(b, o): return struct.unpack_from('<H', b, o)[0]
def u32(b, o): return struct.unpack_from('<I', b, o)[0]
def u64(b, o): return struct.unpack_from('<Q', b, o)[0]

def parse_pe(path):
    with open(path, 'rb') as f:
        b = f.read()
    if b[:2] != b'MZ':
        return None
    pe = u32(b, 0x3c)
    if b[pe:pe+4] != b'PE\0\0':
        return None
    coff = pe + 4
    machine = u16(b, coff)
    nsec = u16(b, coff + 2)
    ts = u32(b, coff + 4)
    opt_size = u16(b, coff + 16)
    chars = u16(b, coff + 18)
    opt = coff + 20
    magic = u16(b, opt)
    pe32plus = magic == 0x20b
    dd = opt + (112 if pe32plus else 96)
    # data dirs: export idx 0, import idx 1
    export_rva = u32(b, dd)
    export_size = u32(b, dd + 4)
    import_rva = u32(b, dd + 8)
    import_size = u32(b, dd + 12)
    secs = []
    so = opt + opt_size
    for i in range(nsec):
        s = so + 40 * i
        name = b[s:s+8].rstrip(b'\0').decode('latin1')
        vsize = u32(b, s + 8); va = u32(b, s + 12)
        rsize = u32(b, s + 16); raw = u32(b, s + 20)
        secs.append((name, va, vsize, raw, rsize))

    def r2o(rva):
        for name, va, vsize, raw, rsize in secs:
            if va <= rva < va + max(vsize, rsize):
                off = rva - va
                if off < rsize:
                    return raw + off
        return None

    exports = []
    if export_rva:
        eo = r2o(export_rva)
        if eo is not None:
            n = u32(b, eo + 24); fn = r2o(u32(b, eo + 32))
            names = []
            if fn is not None:
                for i in range(min(n, 20000)):
                    nro = r2o(u32(b, fn + 4 * i))
                    if nro is None: break
                    end = b.find(b'\0', nro)
                    names.append(b[nro:end].decode('ascii', 'replace'))
            exports = names

    imports = []
    if import_rva:
        io = r2o(import_rva)
        i = 0
        while io is not None and i < 500:
            ent = io + 20 * i
            oft = u32(b, ent); name_rva = u32(b, ent + 12)
            if not oft and not name_rva: break
            no = r2o(name_rva)
            if no is None: break
            end = b.find(b'\0', no)
            dll = b[no:end].decode('ascii', 'replace')
            # collect imported symbol names (both ILT and OFT)
            funcs = []
            try:
                trva = oft if oft else u32(b, ent)
                to = r2o(trva)
                j = 0
                if to is not None:
                    while j < 5000:
                        val = u64(b, to + 8 * j) if pe32plus else u32(b, to + 4 * j)
                        if val == 0: break
                        if pe32plus:
                            if (val >> 63) == 0:
                                h = r2o(val & 0x7fffffff)
                                if h:
                                    e = b.find(b'\0', h + 2)
                                    funcs.append(b[h+2:e].decode('ascii', 'replace'))
                        else:
                            if (val >> 31) == 0:
                                h = r2o(val & 0x7fffffff)
                                if h:
                                    e = b.find(b'\0', h + 2)
                                    funcs.append(b[h+2:e].decode('ascii', 'replace'))
                        j += 1
            except Exception:
                pass
            imports.append((dll, len(funcs), funcs))
            i += 1

    return dict(size=len(b), machine=machine, pe32plus=pe32plus, ts=ts,
                subsystem=u16(b, opt + 68), chars=chars, sections=secs,
                exports=exports, imports=imports)

def main():
    path = sys.argv[1]
    info = parse_pe(path)
    if info is None:
        print('NOT A PE:', path)
        return
    mach = {0x14c: 'x86 (32-bit)', 0x8664: 'x64', 0x1c0: 'ARM', 0xaa64: 'ARM64'}.get(info['machine'], hex(info['machine']))
    ts = datetime.datetime.fromtimestamp(info['ts'], datetime.timezone.utc).strftime('%Y-%m-%d %H:%M:%S UTC') if 0 < info['ts'] < 4102444800 else str(info['ts'])
    print('FILE:', path)
    print('SIZE:', info['size'])
    print('MACHINE:', mach, '| PE32+' if info['pe32plus'] else '| PE32', '| DLL' if info['chars'] & 0x2000 else '| EXE', '| subsystem', info['subsystem'])
    print('TIMESTAMP:', ts)
    print('SECTIONS:', ', '.join(s[0] for s in info['sections']))
    print('NUM_EXPORTS:', len(info['exports']))
    if '--exports' in sys.argv:
        for e in info['exports']:
            print('EXP:', e)
    print('IMPORTED_DLLS:')
    imp_filter = None
    if '--imports-filter' in sys.argv:
        imp_filter = re.compile(sys.argv[sys.argv.index('--imports-filter') + 1], re.I)
    for dll, n, funcs in info['imports']:
        if imp_filter is not None:
            hit = [x for x in funcs if imp_filter.search(x)]
            if hit:
                print('IMP:', dll, '::', ', '.join(hit))
        elif '--imports' in sys.argv:
            print('IMP:', dll, '::', ', '.join(funcs))
        else:
            print('IMP:', dll, '(%d)' % n)
    if '--strings' in sys.argv:
        rx = re.compile(sys.argv[sys.argv.index('--strings') + 1].encode(), re.I)
        with open(path, 'rb') as f:
            b = f.read()
        seen = set()
        for m in re.finditer(rb'[ -~]{4,}', b):
            s = m.group(0)
            if rx.search(s) and s not in seen:
                seen.add(s)
                print('STR:', s.decode('ascii', 'replace')[:300])

if __name__ == '__main__':
    main()

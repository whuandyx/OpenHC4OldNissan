import ctypes as c
import uuid

P = c.c_void_p
D = c.c_uint32


class Query(c.Structure):
    _fields_ = [('size', D), ('name', c.c_wchar_p), ('guid', P), ('version', P),
                ('comment', P), ('namespace', D), ('provider', P), ('context', c.c_wchar_p),
                ('count', D), ('protocols', P), ('query', P), ('addresses', D),
                ('addr', P), ('flags', D), ('blob', P)]


class Blob(c.Structure):
    _fields_ = [('length', D), ('data', P)]


def lookup(address, short, width=0):
    import struct
    w = c.WinDLL('Ws2_32')
    guid = c.create_string_buffer(uuid.UUID('0000'+short+'-0000-1000-8000-00805F9B34FB').bytes_le)
    q = Query(size=c.sizeof(Query), namespace=16, context='('+address+')', guid=c.addressof(guid))
    if width:
        value = guid.raw[:16] if width == 128 else struct.pack("<H",int(short,16))
        item = struct.pack("<16sH2x", value, 0x430 if width == 128 else 0x130)
        raw = struct.pack("<II240sIHH",3,0,item,1,0,65535)
        buf_in = c.create_string_buffer(raw)
        blob = Blob(len(raw), c.addressof(buf_in))
        q.blob = c.addressof(blob)
        short += "/"+str(width)
    h = P()
    flags = 0x1000 | 0x10 | 0x100 | 0x200
    if w.WSALookupServiceBeginW(c.byref(q), flags, c.byref(h)):
        print(short, 'begin', w.WSAGetLastError())
        return
    try:
        while True:
            buf = c.create_string_buffer(65536)
            size = D(len(buf))
            r = Query.from_buffer(buf)
            r.size = c.sizeof(Query)
            if w.WSALookupServiceNextW(h, flags, c.byref(size), buf):
                print(short, 'end', w.WSAGetLastError(), flush=True)
                return
            print(short, 'match', r.name == 'OpenHC Probe', 'addresses', r.addresses, flush=True)
            if r.blob:
                n = D.from_address(r.blob).value
                data = c.string_at(P.from_address(r.blob+c.sizeof(P)).value,n)
                if b'OpenHC Probe' in data or short=='FE35':
                    print('record',data.hex()[:400],flush=True)
    finally:
        w.WSALookupServiceEnd(h)

import datetime
def frame(b): return bytes([0xAB,len(b)>>8,len(b)&255])+b
def tm(d):
    y=d.year
    return frame(bytes([0xFE,0x93,0x80,0,y>>8,y&255,d.month,d.day,d.hour,d.minute,d.second]))
def ring(n,a): return frame(bytes([0xFE,0x72,0x80,1 if a else 2,0])+n.encode())
d=datetime.datetime(2026,11,6,21,40,5); p=tm(d)
# как в прошивке: setTime(data[13],data[12],data[11],data[10],data[9],data[7]*256+data[8])
print("time:", (p[13],p[12],p[11],p[10],p[9],p[7]*256+p[8]), "len ok", p[1]*256+p[2]==len(p)-3)
r=ring("+7 900 123-45-67",True)
print("ring icon",r[6],"msg",bytes(r[8:]).decode(), "len ok", r[1]*256+r[2]==len(r)-3)

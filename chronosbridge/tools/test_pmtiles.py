import struct,gzip,math,io
# ---------- независимый писатель по спецификации ----------
def uv(n):
    o=bytearray()
    while True:
        b=n&0x7F; n>>=7
        if n: o.append(b|0x80)
        else: o.append(b); return bytes(o)
def zz(n): return (n<<1)^(n>>31) if n<0 else n<<1
def pb_len(field,data): return uv(field<<3|2)+uv(len(data))+data
def mvt_tile(lines,extent=4096):
    keys=['class','name']; vals=['primary','minor','service']
    layer=pb_len(1,b'transportation')
    feats=b''
    for cls,pts in lines:
        geo=[]; x=y=0
        geo.append(1|(1<<3)); dx,dy=pts[0][0]-x,pts[0][1]-y; geo+= [zz(dx),zz(dy)]; x,y=pts[0]
        geo.append(2|((len(pts)-1)<<3))
        for px,py in pts[1:]:
            geo+= [zz(px-x),zz(py-y)]; x,y=px,py
        tags=uv(0)+uv(vals.index(cls))
        f=uv(1<<3)+uv(1)+pb_len(2,tags)+uv(3<<3)+uv(2)+pb_len(4,b''.join(uv(g) for g in geo))
        feats+=pb_len(2,f)
    # намеренно: features идут ДО keys/values (как у реальных кодировщиков)
    layer+=feats
    for k in keys: layer+=pb_len(3,k.encode())
    for v in vals: layer+=pb_len(4,pb_len(1,v.encode()))
    layer+=uv(5<<3)+uv(extent)+uv(15<<3)+uv(2)
    # и полигон-слой «water» для проверки пропуска
    water=pb_len(1,b'water')+uv(5<<3)+uv(extent)
    return pb_len(3,water)+pb_len(3,layer)
def hilbert(z,x,y):
    acc=sum(4**t for t in range(z)); n=1<<z; d=0; s=n//2; tx,ty=x,y
    while s>0:
        rx=1 if tx&s else 0; ry=1 if ty&s else 0
        d+=s*s*((3*rx)^ry)
        if ry==0:
            if rx==1: tx=n-1-tx; ty=n-1-ty
            tx,ty=ty,tx
        s//=2
    return acc+d
def enc_dir(entries):  # (id,off,len,run)
    o=uv(len(entries)); last=0
    for e in entries: o+=uv(e[0]-last); last=e[0]
    for e in entries: o+=uv(e[3])
    for e in entries: o+=uv(e[2])
    prev=None
    for i,e in enumerate(entries):
        if i>0 and e[1]==entries[i-1][1]+entries[i-1][2]: o+=uv(0)
        else: o+=uv(e[1]+1)
    return gzip.compress(o)
def write(path,tiles,z,use_leaf):
    items=sorted((hilbert(z,x,y),mvt) for (x,y),mvt in tiles.items())
    data=b''; ents=[]
    for tid,mvt in items:
        g=gzip.compress(mvt); ents.append([tid,len(data),len(g),1]); data+=g
    if use_leaf:
        half=len(ents)//2
        leaf1=enc_dir(ents[:half]); leaf2=enc_dir(ents[half:])
        leafs=leaf1+leaf2
        root=enc_dir([(ents[0][0],0,len(leaf1),0),(ents[half][0],len(leaf1),len(leaf2),0)])
    else:
        root=enc_dir(ents); leafs=b''
    meta=b'{}'
    ro=127; mo=ro+len(root); lo=mo+len(meta); do=lo+len(leafs)
    h=bytearray(127); h[0:7]=b'PMTiles'; h[7]=3
    struct.pack_into('<QQQQQQQQ',h,8,ro,len(root),mo,len(meta),lo,len(leafs),do,len(data))
    struct.pack_into('<QQQ',h,72,len(ents),len(ents),len(ents))
    h[96]=1;h[97]=2;h[98]=2;h[99]=1;h[100]=0;h[101]=z
    struct.pack_into('<iiii',h,102,int(37.0e7),int(55.0e7),int(38.0e7),int(56.0e7))
    open(path,'wb').write(bytes(h)+root+meta+leafs+data)
# ---------- читатель: порт Kotlin ----------
class Varint:
    def __init__(s,b): s.b=b; s.p=0
    def next(s):
        sh=0; r=0
        while True:
            x=s.b[s.p]; s.p+=1; r|=(x&0x7F)<<sh
            if x<0x80: return r
            sh+=7
class PM:
    def __init__(s,path):
        s.f=open(path,'rb'); h=s.read(0,127)
        assert h[:7]==b'PMTiles' and h[7]==3
        s.rootOff,s.rootLen=struct.unpack_from('<QQ',h,8); s.leafOff,=struct.unpack_from('<Q',h,40); s.dataOff,=struct.unpack_from('<Q',h,56)
        s.dirComp=h[97]; s.tileComp=h[98]; assert h[99]==1; s.minZ=h[100]; s.maxZ=h[101]
    def read(s,o,n): s.f.seek(o); return s.f.read(n)
    def dec(s,b,c): return b if c in(0,1) else gzip.decompress(b)
    def rd(s,off,ln):
        r=Varint(s.dec(s.read(off,ln),s.dirComp)); n=r.next(); ids=[];last=0
        for _ in range(n): last+=r.next(); ids.append(last)
        runs=[r.next() for _ in range(n)]; lens=[r.next() for _ in range(n)]; offs=[]
        for i in range(n):
            v=r.next(); offs.append(offs[i-1]+lens[i-1] if (v==0 and i>0) else v-1)
        return ids,runs,lens,offs
    def tile(s,z,x,y):
        tid=hilbert(z,x,y); off,ln=s.rootOff,s.rootLen
        for d in range(4):
            ids,runs,lens,offs=s.rd(off,ln); lo,hi,i=0,len(ids)-1,-1
            while lo<=hi:
                m=(lo+hi)>>1
                if ids[m]<=tid: i=m; lo=m+1
                else: hi=m-1
            if i<0: return None
            if runs[i]>0:
                if tid>=ids[i]+runs[i]: return None
                return s.dec(s.read(s.dataOff+offs[i],lens[i]),s.tileComp)
            off=s.leafOff+offs[i]; ln=lens[i]
        return None
class Pb:
    def __init__(s,b,p,e): s.b=b;s.p=p;s.e=e
    def more(s): return s.p<s.e
    def varint(s):
        sh=0;r=0
        while True:
            x=s.b[s.p]; s.p+=1; r|=(x&0x7F)<<sh
            if x<0x80: return r
            sh+=7
    def skip(s,w):
        if w==0: s.varint()
        elif w==1: s.p+=8
        elif w==2: s.p+=s.varint()
        elif w==5: s.p+=4
        else: raise IOError(w)
def cls_of(c): return {'motorway':2,'trunk':2,'primary':2,'secondary':1,'tertiary':1,'minor':0}.get(c,-1)
def lines(data):
    out=[]; t=Pb(data,0,len(data))
    while t.more():
        tag=t.varint()
        if tag==(3<<3|2):
            n=t.varint(); layer(data,t.p,t.p+n,out); t.p+=n
        else: t.skip(tag&7)
    return out
def layer(b,s,e,out):
    r=Pb(b,s,e); name='';ext=4096;keys=[];vals=[];feats=[]
    while r.more():
        tag=r.varint()
        if tag==(1<<3|2): n=r.varint(); name=b[r.p:r.p+n].decode(); r.p+=n
        elif tag==(2<<3|2): n=r.varint(); feats.append((r.p,r.p+n)); r.p+=n
        elif tag==(3<<3|2): n=r.varint(); keys.append(b[r.p:r.p+n].decode()); r.p+=n
        elif tag==(4<<3|2):
            n=r.varint(); v=Pb(b,r.p,r.p+n); sv=None
            while v.more():
                tg=v.varint()
                if tg==(1<<3|2): m=v.varint(); sv=b[v.p:v.p+m].decode(); break
                v.skip(tg&7)
            vals.append(sv); r.p+=n
        elif tag==(5<<3|0): ext=r.varint()
        else: r.skip(tag&7)
    if name!='transportation': return
    for fs,fe in feats: feature(b,fs,fe,keys,vals,ext,out)
def feature(b,s,e,keys,vals,ext,out):
    r=Pb(b,s,e); typ=0;ts=te=gs=ge=-1
    while r.more():
        tag=r.varint()
        if tag==(2<<3|2): n=r.varint(); ts=r.p; te=r.p+n; r.p+=n
        elif tag==(3<<3|0): typ=r.varint()
        elif tag==(4<<3|2): n=r.varint(); gs=r.p; ge=r.p+n; r.p+=n
        else: r.skip(tag&7)
    if typ!=2 or gs<0: return
    cn=None
    if ts>=0:
        tr=Pb(b,ts,te)
        while tr.more():
            k=tr.varint()
            if not tr.more(): break
            v=tr.varint()
            if k<len(keys) and keys[k]=='class': cn=vals[v] if v<len(vals) else None
    c=cls_of(cn)
    if c<0: return
    g=Pb(b,gs,ge); x=y=0; cur=[]
    def flush():
        nonlocal cur
        if len(cur)>=4: out.append((c,cur))
        cur=[]
    while g.more():
        cmd=g.varint(); i=cmd&7; cnt=cmd>>3
        if i in(1,2):
            for _ in range(cnt):
                dx=g.varint();dy=g.varint()
                x+=(dx>>1)^-(dx&1); y+=(dy>>1)^-(dy&1)
                if i==1: flush()
                cur+= [x/ext,y/ext]
        elif i==7: pass
        else: return
    flush()
def to_m(lat0,lon0,tx,ty,u,v,z):
    n=1<<z; gx=(tx+u)/n; gy=(ty+v)/n
    lon=gx*360-180; lat=math.degrees(math.atan(math.sinh(math.pi*(1-2*gy))))
    return (lon-lon0)*111320*math.cos(math.radians(lat0)),(lat-lat0)*110540
def tile_xy(lat,lon,z):
    n=1<<z; x=math.floor((lon+180)/360*n); r=math.radians(lat)
    y=math.floor((1-math.log(math.tan(r)+1/math.cos(r))/math.pi)/2*n); return x,y
if __name__=='__main__':
    # известные значения номеров тайлов
    assert [hilbert(0,0,0),hilbert(1,0,0),hilbert(1,0,1),hilbert(1,1,1),hilbert(1,1,0),hilbert(2,0,0)]==[0,1,2,3,4,5]
    # кривая непрерывна: соседние номера - соседние тайлы
    for z in (3,4):
        pos={hilbert(z,x,y):(x,y) for x in range(1<<z) for y in range(1<<z)}
        base=sum(4**t for t in range(z))
        for i in range(base,base+4**z-1):
            (a,b),(c,d)=pos[i],pos[i+1]; assert abs(a-c)+abs(b-d)==1
    print('tileId OK')
    lat0,lon0=55.7558,37.6173; z=14
    cx,cy=tile_xy(lat0,lon0,z)
    tiles={}
    for dx in (-1,0,1):
        for dy in (-1,0,1):
            tiles[(cx+dx,cy+dy)]=mvt_tile([('primary',[(0,2048),(2048,2048),(4096,2048)]),('minor',[(2048,0),(2048,4096)]),('service',[(100,100),(200,200)])]) if (dx,dy)==(0,0) else mvt_tile([('minor',[(0,0),(10,10)])])
    for leaf in (False,True):
        write(f'test{int(leaf)}.pmtiles',tiles,z,leaf)
        pm=PM(f'test{int(leaf)}.pmtiles')
        d=pm.tile(z,cx,cy); assert d is not None
        ls=lines(d)
        assert sorted(c for c,_ in ls)==[0,2],ls   # service отброшен, water пропущен
        assert pm.tile(z,cx+5,cy) is None
        # дорога primary идёт по середине тайла с запада на восток: проверим метры
        for c,p in ls:
            if c==2:
                (x1,y1),(x2,y2)=to_m(lat0,lon0,cx,cy,p[0],p[1],z),to_m(lat0,lon0,cx,cy,p[-2],p[-1],z)
                width_m=x2-x1
                exp=40075016.7*math.cos(math.radians(lat0))/(1<<z)
                assert abs(width_m-exp)<exp*0.01,(width_m,exp)
                print('leaf' if leaf else 'root','ширина тайла по дороге: %.0f м (ожидалось %.0f)'%(width_m,exp), 'смещение центра от (0,0): %.0f, %.0f м'%((x1+x2)/2,(y1+y2)/2))
    print('PMTiles + MVT OK')

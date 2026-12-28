#!/usr/bin/env python3
"""把咕咚 res/a1 里的语音片段整理成 PaoBu 语音包（voice.pcm + voice.idx）。仅供个人训练自用。
用法：python3 build_pack.py <a1 文件夹> <输出 assets 文件夹>"""
import sys, os, glob, subprocess, numpy as np
SR = 24000
CN = "零一二三四五六七八九"
def cn(n):
    if n < 10: return CN[n]
    if n < 20: return "十" + (CN[n % 10] if n % 10 else "")
    return CN[n // 10] + "十" + (CN[n % 10] if n % 10 else "")

# 0–99 的数字片段（主播报音色那一套）
NUM_FILES = {0:'fi',1:'fj',2:'fx',3:'g8',4:'gi',5:'gt',6:'h4',7:'he',8:'hp',9:'i0',10:'fk',
  11:'fo',12:'fp',13:'fq',14:'fr',15:'fs',16:'ft',17:'fu',18:'fv',19:'fw',20:'fy',21:'fz',
  22:'g0',23:'g1',24:'g2',25:'g3',26:'g4',27:'g5',28:'g6',29:'g7',30:'g9',31:'g_',32:'ga',33:'gb',
  34:'gc',35:'gd',36:'ge',37:'gf',38:'gg',39:'gh',40:'gj',41:'gk',42:'gl',43:'gm',44:'gn',45:'go',
  46:'gp',47:'gq',48:'gr',49:'gs',50:'gu',51:'gv',52:'gw',53:'gx',54:'gy',55:'gz',56:'h0',57:'h1',
  58:'h2',59:'h3',60:'h5',61:'h6',62:'h7',63:'h8',64:'h9',65:'h_',66:'ha',67:'hb',68:'hc',69:'hd',
  70:'hf',71:'hg',72:'hh',73:'hi',74:'hj',75:'hk',76:'hl',77:'hm',78:'hn',79:'ho',80:'hq',81:'hr',
  82:'hs',83:'ht',84:'hu',85:'hv',86:'hw',87:'hx',88:'hy',89:'hz',90:'i1',91:'i2',92:'i3',93:'i4',
  94:'i5',95:'i6',96:'i7',97:'i8',98:'i9',99:'i_'}

CLIPS = {  # key -> (文件, 说明)
  'n100': ('fl', '一百'), '百': ('ia', '百'), '两': ('ec', '两'),
  '公里': ('e6', ''), '米': ('ej', ''), '分': ('f9', ''), '秒': ('ji', ''), '小时': ('dx', ''),
  '配速': ('ig', ''), '步频': ('m1', ''), '时长': ('bm', ''), '最后': ('e7', ''),
  '开始跑步': ('j6', ''), '本次跑步目标': ('j5', ''), '你已经跑步': ('j4', ''),
  '最近一公里用时': ('fd', ''), '最近五百米用时': ('fc', ''),
  '你已经领先': ('ea', ''), '你已经落后': ('x', ''), '和目标配速基本一致': ('jz', ''),
  '最后一公里加油吧': ('c7', ''), '建议配速控制在': ('je', ''),
  '加油跑快一点': ('kb', ''), '适当放松跑慢一点': ('kc', ''),
  '配速偏快可以适当调整自己节奏后面里程只需': ('ii', ''), '的配速就能完成目标': ('n6', ''),
  '配速有点落后了加油加油': ('il', ''), '当前配速为': ('bc', ''),
  '低于目标配速跑快一点': ('jb', ''), '超过目标配速跑慢一点': ('ja', ''),
  '当前步频': ('m5', ''), '高于目标步频': ('k5', ''), '低于目标步频': ('k8', ''), '和目标步频基本一致': ('jy', ''),
  '运动已暂停': ('jx', ''), '运动已恢复': ('jw', ''), '完成目标': ('c9', ''), '平均配速': ('n', ''),
  '超过目标成绩': ('by', ''), '距离目标成绩还差': ('q', ''), '太棒了': ('i', ''),
  '运动结束放松一下吧': ('c0', ''), '运动结束赶快拉伸一下吧': ('bz', ''),
  '目标已经完成一半加油加油': ('dp', ''), '即将完成目标再加把劲儿': ('dj', ''),
  'GPS信号丢失': ('dk', ''), 'GPS信号已恢复': ('dl', ''), '准备好与咕咚一起奔跑吧': ('l', ''),
  '保持的很好继续加油': ('jc', ''), '坚持住你可以的': ('e2', ''), '好样的': ('dn', ''),
  '你的目标还未完成': ('c1', ''), '准备': ('iw', ''), '开始': ('lu', ''),
  # 音效
  'sfx_tick1': ('ek', ''), 'sfx_tick2': ('ep', ''), 'sfx_tick3': ('eu', ''), 'sfx_tick4': ('ez', ''),
  'sfx_ding': ('bg', ''), 'sfx_dingdong': ('bf', ''),
}
for n, f in NUM_FILES.items():
    CLIPS[f'n{n}'] = (f, cn(n))

def decode(path):
    raw = subprocess.run(['ffmpeg', '-v', 'quiet', '-i', path, '-ac', '1', '-ar', str(SR), '-f', 's16le', '-'], capture_output=True).stdout
    return np.frombuffer(raw, np.int16).astype(np.float32) / 32768

def trim_norm(a, sfx):
    if sfx:  # 音效只去掉开头静音，保持原响度
        idx = np.where(np.abs(a) > 0.02)[0]
        a = a[idx[0]:] if len(idx) else a
        if a.size > SR * 0.5: a = a[:int(SR * 0.5)]
        return a
    pk = np.max(np.abs(a)) + 1e-9
    idx = np.where(np.abs(a) > pk * 0.03)[0]
    if len(idx):
        pad = int(SR * 0.02)
        a = a[max(0, idx[0] - pad): min(len(a), idx[-1] + pad)]
    # 按语音段 RMS 统一响度
    frames = a[: len(a) // 240 * 240].reshape(-1, 240)
    e = np.sqrt((frames ** 2).mean(1))
    voiced = e[e > e.max() * 0.1] if e.size else e
    rms = np.sqrt((voiced ** 2).mean()) if voiced.size else 1e-3
    a = a * (0.13 / max(rms, 1e-4))
    p = np.max(np.abs(a))
    if p > 0.97: a = a * (0.97 / p)
    f = min(len(a) // 4, int(SR * 0.005))
    if f: a[:f] *= np.linspace(0, 1, f); a[-f:] *= np.linspace(1, 0, f)
    return a

def main(src, out):
    files = {os.path.splitext(os.path.basename(p))[0]: p for p in glob.glob(os.path.join(src, '**', '*'), recursive=True)
             if p.lower().endswith(('.mp3', '.wav', '.ogg', '.m4a'))}
    os.makedirs(out, exist_ok=True)
    lines, blob, off = [f'#sr\t{SR}'], [], 0
    for key, (f, note) in CLIPS.items():
        if f not in files: print('缺少', key, f); continue
        pcm = (trim_norm(decode(files[f]), key.startswith('sfx_')) * 32767).astype(np.int16)
        blob.append(pcm.tobytes()); lines.append(f'{key}\t{off}\t{len(pcm)}\t{note or key}'); off += len(pcm)
    open(os.path.join(out, 'voice.pcm'), 'wb').write(b''.join(blob))
    open(os.path.join(out, 'voice.idx'), 'w', encoding='utf-8').write('\n'.join(lines) + '\n')
    print(f'{len(lines)-1} 段, {off/SR:.1f} 秒, {off*2/1048576:.1f} MB')

if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2])

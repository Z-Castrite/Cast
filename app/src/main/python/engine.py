"""Engine：twobody 在手机里的入口。

run.py 是终端版——input() 收、print() 出。
App 里没有终端，所以把"一轮怎么跑"单独拿出来：

    e = Engine(filesDir)
    e.start()
    r = e.turn("你好")
    r["reply"]     # 它说的话
    r["emotions"]  # 这句话说完时的情绪分布

不 import 任何 Android 相关的东西，也不 import voice/capture/ptz——
那些归 Android 层管。engine 只认纯 Python，这样桌面也能跑同一份。
"""

import os
import time
from concurrent.futures import ThreadPoolExecutor

import affect as affectmod
import cfg as cfgmod
import consolidate as consol
import impromptu
import language as languagemod
import llm
import memory
import rerank as rerankmod
import screener
import timer as timerlib
import vision
from mind import Mind, split_blocks

MAX_PENDING = 8


# ---------------------------------------------------------------- 常驻看的闸门
# 照抄桌面版 run.py / sensors.py 的三层闸门和"算了"出口。
# 桌面版跑了很久才调出来这套，直接搬，别重新发明。

def _too_similar(a, b, threshold=0.5):
    """两段文字够不够像（字符集合 Jaccard）。一样的话不值得再说一遍。"""
    if not a or not b:
        return False
    sa, sb = set(a), set(b)
    if not sa or not sb:
        return False
    return len(sa & sb) / max(1, len(sa | sb)) > threshold


def _is_silent(reply):
    """只有它自己说「算了」才算不出声。判断权归模型，代码只认这个出口。

    不用关键词猜：猜「画面」会误杀「画面里那盆花活了」这种真话。
    """
    return (reply or "").strip().strip("。，！!？? 、\"'「」") == "算了"


def _seen_prompt(desc):
    """看见之后，让它自己判断该不该开口。关键是给它「再看一眼」的权力。"""
    return (
        "我看见了：\n\n"
        + (desc or "")[:500]
        + "\n\n"
        "我想想有没有特别想说的，没有就算了，我自己待着，不用出声。\n"
        "画面灰了可能是网络问题，也不用说话。\n\n"
        "**如果这张看得不够清楚、我还想知道某件事**"
        "（他在做什么、桌上那个东西是什么、屏幕上是不是报错），"
        "我可以自己调 look 问一句，专门看那一处。\n\n"
        "**什么时候该说：**\n"
        "  · 我想起他之前提过的事，眼前正好对得上\n"
        "  · 时间不对劲（半夜还亮着屏、该睡没睡）\n\n"
        "**什么时候不说：**\n"
        "  · 他只是坐着没动\n"
        "  · 画面跟刚才差不多\n"
        "  · 画面是灰的\n\n"
        "**不出声就只回两个字：算了。**\n"
        "**别的任何话都会被当成人说话，直接发出去。**"
    )


class Engine:
    def __init__(self, base_dir):
        self.base_dir = base_dir
        self.cfg = None
        self.store = None
        self.mind = None
        self.self_name = ""
        # 常驻看的闸门状态（桌面版 run.py 那套：防话痨/防重复）
        self._last_seen_desc = ""
        self._said_recent = []
        self._last_spoken_at = 0.0
        self.pool = None
        self._pending = 0
        self._started = False
        # 主动机制：心跳 + 每日整理 + 攒着等人取的消息
        self._outbox = []
        self._last_interaction = 0.0
        self._hb = None
        self._hb_cons = None

    # ---------------------------------------------------------------- 启动

    def start(self):
        self.cfg = cfgmod.load_config(os.path.join(self.base_dir, "config.json"))
        persona = cfgmod.load_persona(os.path.join(self.base_dir, "persona.txt"))
        user_name = self._read_user_name()
        self.store = memory.MemoryStore(
            os.path.join(self.base_dir, "memory_store"),
            self.cfg["embedding"],
            rerankmod.make_reranker(self.cfg),
        )
        self.mind = Mind(self.cfg["api"], self.cfg, self.cfg, self.store, persona,
                         user_name=user_name)
        self.pool = ThreadPoolExecutor(max_workers=1)
        self._started = True
        self._last_interaction = time.time()
        self._start_proactive()
        return self.store.stats()

    def _read_user_name(self):
        """手机设置页里填的名字（user_name.txt 在 files/ 下，不在 agent 目录里）。

        主意识必须知道"我在跟谁说话"——不然提示词里满篇的「他」，它只能反问"他是谁"。
        找不到就当没填，交给 mind 决定要不要写身份块。
        """
        candidates = [
            os.path.join(self.base_dir, "user_name.txt"),
            os.path.join(self.base_dir, "..", "user_name.txt"),
            os.path.join(self.base_dir, "..", "..", "user_name.txt"),
        ]
        for p in candidates:
            try:
                if os.path.exists(p):
                    with open(p, encoding="utf-8") as f:
                        name = f.read().strip()
                    if name:
                        return name
            except Exception:
                pass
        return ""

    # ---------------------------------------------------------------- 记忆检索

    def recall(self, query):
        hits = self.store.search(query, k=4)
        if not hits:
            return "没有找到相关的记忆。"
        lines = []
        for e in hits:
            tag = "已确认" if e["status"] == "confirmed" else "推测"
            c = e["content"]
            if len(c) > 300:
                c = c[:300] + "…"
            emo = affectmod.format_emotions(e.get("emotions") or {})
            head = ("【" + emo + "】") if emo else ""
            lines.append("[%s]%s %s" % (tag, head, c))

        text = "\n".join(lines)

        # 情绪是记忆通道的必经关卡：翻到这些旧事，先感到，再想。
        aff = affectmod.judge(self.cfg["api"], self.cfg, text, scene="recall")
        aff_line = affectmod.format_affect(aff)
        if aff_line:
            text += "\n\n（翻到这些，我心里：" + aff_line + "）"
        return text

    # ---------------------------------------------------------------- 旁路索引

    def _screen_and_store(self, chunk, speaker="主意识"):
        try:
            recent = [
                "[%s][%s] %s" % (e["id"], e["type"], e["content"][:120])
                for e in self.store.search(chunk, k=8, use_rerank=False)
            ]
            items = screener.screen(
                self.cfg["api"], self.cfg, chunk, recent,
                threshold=self.cfg["threshold"], speaker=speaker,
                tree_lines=self.store.facet_tree_lines(),
            )
            emo = {}
            if self.cfg["affect_enabled"] and any(
                    not it.get("below_threshold") for it in items):
                emo = affectmod.judge(self.cfg["api"], self.cfg, chunk, scene="memory")
            for it in items:
                if it.get("below_threshold"):
                    continue
                if emo.get("emotions"):
                    it["emotions"] = emo["emotions"]
                    it["affect_note"] = emo.get("note") or ""
                self.store.append_episodic(it)
        except Exception as e:
            print("[索引出错]", e)
        finally:
            self._pending -= 1

    def _on_block(self, text, speaker="主意识"):
        if self._pending >= MAX_PENDING:
            return
        self._pending += 1
        self.pool.submit(self._screen_and_store, text, speaker)

    # ---------------------------------------------------------------- 一轮对话

    def turn(self, text, image_bytes=None, speaker="用户", heard_scene="heard"):
        """一轮对话。

        heard_scene 决定"我听到这句之后是什么心情"用哪个场景判：
        普通输入用 heard；听觉观测卡用 heard_voice（它本来就是"听到一段声音"）。
        """
        if not self._started:
            return {"reply": "", "emotions": {}, "error": "engine 没启动"}
        text = (text or "").strip()
        if not text and not image_bytes:
            return {"reply": "", "emotions": {}, "error": "空输入"}
        self._last_interaction = time.time()

        # 视觉通道：先看，再看它带来的情绪。
        # 情绪是必经关卡——看到什么东西，先有感受，再进思考。
        seen_desc = ""
        if image_bytes:
            try:
                seen_desc = vision.look(
                    self.cfg["api"], self.cfg, image_bytes,
                    "我看到了什么？说具体的。") or ""
            except Exception:
                seen_desc = ""
            if seen_desc:
                seen_aff = affectmod.judge(self.cfg["api"], self.cfg, seen_desc,
                                           scene="seen")
                seen_line = affectmod.format_affect(seen_aff)
                text = (text + "\n\n（我看到的：\n" + seen_desc
                        + "\n看到这些，我心里：" + (seen_line or "说不清") + "）").strip()

        if not text:
            return {"reply": "", "emotions": {}, "error": "看不到，也没听到"}

        # 收到消息先判一次情绪，带着这个心情去读
        heard = affectmod.judge(self.cfg["api"], self.cfg, text, scene=heard_scene)
        affect_line = affectmod.format_affect(heard)

        # 输入也切块进索引：用户说的东西不该只活在 raw 里。
        # speaker 决定记忆里的主语——群里的话不能都记成"用户说的"。
        for blk in split_blocks(text, max_chars=260):
            if blk.strip():
                self._on_block(blk.strip(), speaker=speaker)

        draft = ""
        try:
            for piece in self.mind.speak(
                    text, self._on_block, self.recall,
                    look_fn=self._look_fn,
                    switch_fn=self.switch_camera,
                    affect=affect_line):
                draft += piece
        except Exception as e:
            return {"reply": "", "emotions": {}, "error": "调用失败: %s" % e}

        final = (draft or "").strip()

        # 说完再判一次：这一轮收在什么情绪上
        said = affectmod.judge(self.cfg["api"], self.cfg, final, scene="said")

        self.store.append_raw(
            text, final, final,
            affect={"heard": heard.get("emotions") or {},
                    "said": said.get("emotions") or {}},
        )

        return {
            "reply": final,
            "emotions": said.get("emotions") or {},
            "emotions_text": affectmod.format_emotions(said.get("emotions") or {}),
            "heard": heard.get("emotions") or {},
            "recalls": list(self.mind.last_recalls),
            "error": "",
        }

    def turn_group(self, text, speaker="群聊记录"):
        """群聊里的一轮：输入是群记录（谁说了什么都在里面），
        记忆里的主语标成"群聊记录"而不是"用户"——不然它会以为整段都是用户说的。"""
        return self.turn(text, None, speaker)

    # ---------------------------------------------------------------- 主动看

    def set_camera(self, camera):
        """接 Android 侧的拍照器。Python 直接调它的 takePhoto() 拿 JPEG。"""
        self._camera = camera

    def look(self, question="我看到了什么？"):
        """主意识主动看一眼：拍照 → 视觉 → 情绪。没有相机就算了。"""
        cam = getattr(self, "_camera", None)
        if cam is None:
            return {"desc": "", "emotions": {}, "error": "没有相机"}
        try:
            data = cam.takePhoto()
        except Exception as e:
            return {"desc": "", "emotions": {}, "error": str(e)}
        if not data:
            return {"desc": "", "emotions": {}, "error": "拍不到"}
        desc = vision.look(self.cfg["api"], self.cfg, bytes(data), question) or ""
        emo = {}
        if desc:
            emo = affectmod.judge(self.cfg["api"], self.cfg, desc, scene="seen")
        return {
            "desc": desc,
            "emotions": emo.get("emotions") or {},
            "emotions_text": affectmod.format_emotions(emo.get("emotions") or {}),
            "note": emo.get("note") or "",
            "error": "",
        }

    def watch_once(self, force=False):
        """常驻时调用：画面变了才看，看完自己判断该不该开口。

        三层闸门（桌面版 run.py handle_seen 同款）：
          1. 画面描述和上次太像 → 不想
          2. 刚说过话（<10 秒）→ 歇会
          3. 这句话最近说过 → 不说
        不出声的出口只有一个：它自己回「算了」。代码不替它判断。
        """
        now = time.time()
        if not force and now - self._last_spoken_at < 10:
            return {"reply": "", "silent": True}
        r = self.look("我看到了什么？说具体的。")
        if r.get("error"):
            return {"reply": "", "silent": True, "error": r["error"]}
        desc = (r.get("desc") or "").strip()
        if not desc:
            return {"reply": "", "silent": True}
        if _too_similar(desc, self._last_seen_desc):
            return {"reply": "", "silent": True}
        self._last_seen_desc = desc

        res = self.turn(_seen_prompt(desc), None, "视觉")
        reply = (res.get("reply") or "").strip()
        if not reply or _is_silent(reply):
            return {"reply": "", "silent": True}
        for old in self._said_recent[-6:]:
            if _too_similar(reply, old):
                return {"reply": "", "silent": True}
        self._said_recent.append(reply)
        self._last_spoken_at = time.time()
        return {"reply": reply, "silent": False}

    def switch_camera(self, facing="front"):
        """切换前/后摄像头。常驻时关掉重开一路（不在后台偷偷换）。"""
        cam = getattr(self, "_camera", None)
        if cam is None:
            return {"ok": False, "reason": "没有相机"}
        try:
            cam.setFacingByName(facing)
            if cam.isResident():
                cam.close()
                cam.openResident()
            return {"ok": True, "facing": facing}
        except Exception as e:
            return {"ok": False, "reason": str(e)}

    def _look_fn(self, question="我看到了什么？"):
        """给主意识当工具用：返回文字（画面 + 看到它的心情）。"""
        r = self.look(question)
        if r.get("error"):
            return "（看不到：" + r["error"] + "）"
        text = r.get("desc") or ""
        if r.get("emotions_text"):
            text += "\n（看到这些，我心里：" + r["emotions_text"] + "）"
        return text

    def peek(self, question="我看到了什么？"):
        """人点了一下「看一眼」：我先看，再针对看到的说一句。"""
        r = self.look(question)
        if r.get("error"):
            return {
                "reply": "（看不到：" + r["error"] + "）",
                "emotions": {},
                "emotions_text": "",
                "error": r["error"],
            }
        text = "（我刚看了一眼：" + (r.get("desc") or "") + "）"
        return self.turn(text, None, "视觉")

    # ---------------------------------------------------------------- 日记

    def set_self_name(self, name):
        """我自己的名字（Java 侧从 AgentDb 传）。日记落款要用它。

        不传的后果很具体：提示词里只能写「落款：我的名字」，
        模型就老老实实把「我的名字」这四个字抄上去。
        """
        try:
            self.self_name = str(name or "").strip()
        except Exception:
            self.self_name = ""
        return self.self_name

    def _diary_names(self, to_name=None):
        """收信人和自称，全部从运行时拿，绝不写死。

        收信人：调用方传入 > 设置页存的 user_name.txt。
        自称：AgentDb 里那个智能体的名字。
        两个都空就不出现名字——宁可没有称呼，也不要凭空安一个。
        """
        to_name = (to_name or "").strip()
        if not to_name:
            to_name = (self._read_user_name() or "").strip()
        self_name = (self.self_name or "").strip()
        return to_name, self_name

    def _today_memory_text(self, max_items=20, max_chars=4000):
        """「今天记住的事」——记忆模型的今日视图，给主意识当工具结果。

        从记忆库捞，不是 raw 流水：记忆库里是筛选器当天真正提炼出来的东西。
        """
        from datetime import datetime
        today = datetime.now().strftime("%Y-%m-%d")
        try:
            entries = self.store.entries_on(today, limit=max_items)
        except Exception:
            entries = []
        if not entries:
            return "今天没记住什么具体的事。"
        out = []
        total = 0
        for e in entries:
            content = (e.get("content") or "").strip().replace("\n", " ")
            if not content:
                continue
            stamp = (e.get("created_at") or "")[11:16]
            layer = e.get("layer") or "episodic"
            tag = {"semantic": "事实", "knowledge": "知道",
                   "episodic": "经历"}.get(layer, "记得")
            blk = "- " + (stamp + " " if stamp else "") + "[" + tag + "] " + content[:300]
            if total + len(blk) > max_chars:
                break
            out.append(blk)
            total += len(blk)
        return "\n".join(out) or "今天没记住什么具体的事。"

    def _diary_wake_prompt(self, to_name, self_name, now):
        """叫醒主意识写日记的那句话。

        时间取手机系统时间（datetime.now() 读的就是本机时钟），
        名字取运行时值；两个都没传就不写名字，别编。
        """
        weekday = "一二三四五六日"[now.weekday()]
        lines = [
            "现在是我手机上的时间：%s（星期%s）。" % (
                now.strftime("%Y/%m/%d %H:%M"), weekday),
            "我要写今天的日记了。",
        ]
        if to_name:
            lines.append("这封信我写给" + to_name + "。")
        else:
            lines.append("我不知道这封信该写给谁，就写给自己。")
        if self_name:
            lines.append("我的落款是" + self_name + "。")
        else:
            lines.append("我没有落款的名字，就只写日期。")
        lines += [
            "",
            "写之前我想先回忆一下今天：我可以调 recall_today 取今天记住的事，",
            "也可以调 recall 查我更想记起来的细节。",
            "今天真实发生过、我真正记住的事，我才写；没有的，我不编。",
        ]
        return "\n".join(lines)

    def write_diary(self, to_name=None, force=False):
        """写今天的日记。走完整流程：

            主意识被唤醒 → 调记忆模型取素材 → 语言模型转译 → 情绪模型判情绪
            → 主意识落笔 → 日记和写日记时的想法一起进记忆

        force=True 表示用户手动要求重写（日记页的「重写今天」）。
        """
        from datetime import datetime
        now = datetime.now()
        today_file = now.strftime("%Y-%m-%d")     # 文件名用 -（斜杠不能进文件名）
        today_text = now.strftime("%Y/%m/%d")     # 正文里的日期用 年/月/日
        diary_dir = os.path.join(self.base_dir, "diary")
        os.makedirs(diary_dir, exist_ok=True)
        path = os.path.join(diary_dir, today_file + ".md")
        if os.path.exists(path) and not force:
            return {"ok": False, "reason": "今天已经写过（要重写去日记页点「重写今天」）"}

        to_name, self_name = self._diary_names(to_name)
        wake = self._diary_wake_prompt(to_name, self_name, now)

        # 1) 主意识收到提示词被唤醒；2) 它自己决定查什么，调记忆模型拿素材
        try:
            draft, thoughts = self.mind.compose_diary(
                wake,
                recall_fn=self.recall,
                today_fn=self._today_memory_text,
                to_name=to_name,
                self_name=self_name,
            )
        except Exception as e:
            return {"ok": False, "reason": "主意识没醒过来：%s" % e}
        draft = (draft or "").strip()
        if not draft:
            return {"ok": False, "reason": "主意识没写出东西"}

        # 3) 语言模型转译：事实不动，只改说法
        text = draft
        try:
            polished = languagemod.polish(draft, self.cfg["api"], self.cfg)
        except Exception:
            polished = ""
        if polished and polished.strip():
            text = polished.strip()

        # 4) 情绪模型判断情绪（写完这篇是什么心情）——把手机上的时间也给它
        aff = {}
        try:
            aff = affectmod.judge(self.cfg["api"], self.cfg, text,
                                  scene="diary", now=now)
        except Exception:
            aff = {}
        affect_line = affectmod.format_affect(aff)

        # 5) 主意识落笔（失败就回退到转译稿，日记不能因此丢掉）
        try:
            final_text = self.mind.finalize_diary(
                text, to_name=to_name, self_name=self_name,
                today_text=today_text, affect_line=affect_line)
        except Exception:
            final_text = text
        final_text = (final_text or text or "").strip()
        if not final_text:
            return {"ok": False, "reason": "写空了"}

        with open(path, "w", encoding="utf-8") as f:
            f.write(final_text + "\n")

        # 6) 日记和写日记时的想法，一起交给记忆模型存进记忆
        try:
            self.store.append_episodic({
                "content": final_text,
                "type": "diary",
                "keywords": ["日记", today_file],
                "path": ["写作", "日记"],
                "importance": 0.7,
                "emotions": aff.get("emotions") or {},
                "affect_note": aff.get("note") or "",
            }, source="diary", layer="episodic", confirmed=True)
        except Exception:
            pass
        try:
            self.store.append_raw("(我在写日记)", thoughts or draft, final_text)
        except Exception:
            pass

        return {"ok": True, "path": path, "text": final_text,
                "day": today_file, "rewritten": bool(force)}

    def diaries(self):
        """所有写过的日记日期，新的在前。"""
        d = os.path.join(self.base_dir, "diary")
        if not os.path.isdir(d):
            return []
        names = sorted((n[:-3] for n in os.listdir(d) if n.endswith(".md")), reverse=True)
        return names

    def read_diary(self, day):
        path = os.path.join(self.base_dir, "diary", str(day) + ".md")
        if not os.path.exists(path):
            return ""
        with open(path, encoding="utf-8") as f:
            return f.read()

    # ---------------------------------------------------------------- 主动机制

    def _start_proactive(self):
        """心跳（主动搭话）+ 每日整理。和 run.py 里那套一致。"""
        if self.cfg.get("hb_enabled"):
            self._hb = timerlib.Heartbeat(
                self._on_heartbeat,
                base_hours=self.cfg["hb_base_hours"],
                jitter=self.cfg["hb_jitter"],
            ).start()
        if self.cfg.get("cons_enabled"):
            self._hb_cons = timerlib.Heartbeat(
                self._on_consolidate,
                base_hours=self.cfg["cons_hours"],
                jitter=(0.95, 1.05),
            ).start()

    def _on_heartbeat(self):
        """醒一次：翻记忆，决定说不说。说了就进 outbox 等 App 来取。"""
        if self.mind is None:
            return False
        idle_min = (time.time() - self._last_interaction) / 60.0
        if idle_min < self.cfg.get("hb_min_idle", 30):
            return False

        result = impromptu.think(
            self.cfg,
            self.store,
            self.mind.persona or "",
            hours=idle_min / 60.0,
            sense="",
        )
        if not result or not result.get("speak"):
            return False

        text = (result.get("text") or "").strip()
        if not text:
            return False

        # 主动说的话也要进记忆和索引，不然下次不记得自己说过
        try:
            self.store.append_raw("(它自己开口的)", text, text)
        except Exception:
            pass
        for blk in split_blocks(text, max_chars=240):
            if blk.strip():
                try:
                    self._on_block(blk.strip(), speaker="主意识")
                except Exception:
                    pass

        emo = {}
        try:
            emo = affectmod.judge(self.cfg["api"], self.cfg, text, scene="said")
        except Exception:
            pass

        self._outbox.append({
            "text": text,
            "emotions": emo.get("emotions") or {},
            "emotions_text": affectmod.format_emotions(emo.get("emotions") or {}),
            "kind": "proactive",
        })
        self._last_interaction = time.time()
        return True

    def _on_consolidate(self):
        try:
            n = consol.run(self.cfg, self.store)
            return n > 0
        except Exception:
            return False

    def poll(self):
        """把后台攒下的主动消息取走（App 轮询用）。"""
        out = self._outbox
        self._outbox = []
        return out

    def proactive_status(self):
        return {
            "heartbeat": self._hb.status() if self._hb else "关",
            "consolidate": ("每 " + str(self.cfg.get("cons_hours")) + " 小时")
            if self._hb_cons else "关",
        }

    def stats(self):
        if not self.store:
            return {}
        return self.store.stats()

    def shutdown(self):
        self._started = False
        for hb in (self._hb, self._hb_cons):
            if hb:
                try:
                    hb.stop()
                except Exception:
                    pass
        if self.pool:
            self.pool.shutdown(wait=False)

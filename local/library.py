"""Local reader catalogue with a separate, explicitly downloaded test library."""

from __future__ import annotations

from contextlib import closing
import re
import sqlite3
from pathlib import Path

from tts.common import (
    canonical_text,
    chapter_number,
    digest,
    utf16_len,
    sentence_spans,
    bounded_spans,
)


class LocalLibrary:
    DEMO_BOOK_ID = "studio-demo"
    DEMO_BOOK_TITLE = "山页试音 · 雨后小镇"
    DEMO_CHAPTERS = (
        (
            "rain-1",
            0,
            1,
            "第1章 雨后",
            "雨停了，窗台上还留着几滴水。林舟推开书店的门，闻到旧纸张和木头的气息。\n\n老人抬起头，平静地说：“你要找的那本书，就在最里面。”",
        ),
        (
            "rain-2",
            1,
            2,
            "第1章 狗杂种",
            """“少爷，你醒了，谢天谢地！”\n
石破天缓缓睁开眼睛，意识还迷迷糊糊，尚未搞清状况。耳边忽然传来一声如银铃般清脆的叫声。他转头望去，一张俏脸带着惊喜之色抢上前来。\n
乍闻这声音，石破天还以为自己回到了长乐帮，眼前的漂亮姑娘是侍剑。可仔细一看，才发现是个十三四岁的陌生小姑娘。她身穿淡绿衣裙，头梳双丫髻，模样娇俏可人。\n
石破天心中一阵失落，目光左右扫视，这才发现自己身处一个陌生房间。房间很大，陈设精美华贵，对面墙上还挂着一副弓箭、一柄长剑，此刻自己正躺在一张大床上。\n
他开口问小姑娘：“小妹妹，你是谁？我怎么在这里？这里是长乐帮吗？”\n
石破天只记得，前一刻自己还在山上喝酒。妈妈死了，而自己到底是谁，似乎永远都无法知道了。心中苦闷，他一杯接着一杯，喝了不少酒，最后也不知怎么就睡了过去。\n
可醒来怎么就到这儿了？难道是贝先生又把自己接到长乐帮了？\n
小姑娘说道：“少爷，我是小荷啊！这里是你卧房啊，你都不记得了吗？你骑马打猎摔了一跤，昏迷了五天了。长乐帮是什么帮派？这里是你林家福威镖局啊！”\n
说着，眼圈都红了，刚才的惊喜变成了惊吓。她心想：“少爷好不容易醒来，结果连我都不认识了，难道真的摔坏脑子了？不行，得赶紧去告诉夫人！”\n
石破天一脸茫然，回答道：“福威镖局，我家？我家在山上，不是这里，我也不姓林。小妹妹，你认错人了。”\n
确定自己不认识这个叫小荷的姑娘，也确定自己没有这么漂亮的卧房。他双手一撑，想要爬起床来，可刚起来一点，又“砰”的一声摔在床上——双手无力，根本爬不起来。\n
小荷一惊，急忙说道：“少爷，你都昏迷五天了，只喝了些汤水，身体还很虚弱，好生躺着，我去叫夫人来！”\n
说完，便急匆匆出门去了。\n
石破天躺在床上，看着自己修长白嫩、毫无力气的双手，惊得呆住了。转眼他踹开被子，撸起裤腿查看腿上那雪花六出的伤疤，却发现伤疤也不见了。\n
他心里翻江倒海：这不是自己的手，也不是自己的腿。自从练成太玄经，自己就不可能会如此虚弱，别说五天没吃饭，就是一个月也不至于爬不起床。这到底是怎么回事？\n
他暗运内息，发现丹田内力稀薄，若有似无，那一身惊天动地的内力竟消失不见了。这让他惊骇欲绝，比当初在长乐帮发现身上突然长出自己不知道的疤痕还要匪夷所思。\n
他心想，这肯定是在做梦，于是用力一掐手臂，“哎哟”一声痛哼出声。\n
“平儿，平儿，你醒啦！这些天急死妈妈了！”\n
门外忽然传来一声妇女惊喜的呼喊，脚步声匆匆。石破天回过神来，知道那个什么夫人到了。\n
“吱呀”一声，夫人推开门，身后跟着小荷，两人一脸关切地走上前来。夫人问道：“平儿，怎么样？好不容易醒来，小荷说你又不认人了，别吓妈妈，快让妈妈看看。”\n
说着，伸手便要去抚摸石破天的脸颊。\n
石破天侧过头，怔怔看着眼前满脸慈爱的中年妇人，觉得老天喜欢跟他开玩笑。眼前场景太熟悉了，只是石夫人变成了眼前的这位夫人。\n
半晌才开口说道：“夫人，你认错人了，我不是你的儿子，我叫狗……狗……”\n
“狗杂种”差点脱口而出，石破天已经知道这不是个好名字，及时忍住了。可他又不知道该叫自己什么，石破天、史亿刀都不是自己的真名，如今更是不知为何，好像连身体都不是自己的了。这一切实在让他感觉像是在做梦。\n
那夫人听儿子认不出自己，还说着胡话，叫自己“夫人”，瞬间眼泪就下来了。坐上床沿，拉着石破天的手叫道：“平儿，我是你娘啊，你再仔细看看。”\n
石破天说道：“夫人，我娘昨天刚刚死了，你认错人了。我也不知道怎么突然到了这里，小荷说这里是福威镖局，镖局是干什么的？打飞镖的地方吗？”\n
说到妈妈死了，石破天心里一阵酸楚。\n
那夫人一听，差点背过气去。旁边的小荷也是目瞪口呆，心里不住念叨：“完了完了，少爷真成傻子了，竟然当面咒自己老娘死了。”\n
那夫人到底是江湖女侠，知道儿子可能是摔坏了脑子丢失记忆，很快振作起来，一边抹泪一边对小荷说道：“小荷，你快快去请大夫过来看看平儿。”\n
小荷应道：“好的，夫人。”领命而去。\n
这夫人一直拉着石破天的手，神情慈爱又忧心。石破天之前只在闵柔身上感受过，但也知道她肯定也一样认错了。\n
开口说道：“夫人，我没有病，只是没有力气，你是认错人了。”\n
那夫人道：“平儿，你是妈身上掉下来的肉，从小到大都没离开半步，妈怎么会认错人呢？你是前几天坠马摔倒脑袋了，别担心，大夫会给你治好的。”\n
石破天见这夫人说得情真意切，心里也重重疑惑，对那夫人说道：“夫人，房间里有镜子吗？”\n
那夫人虽然疑惑，但还是起身去房里拿了一面铜镜过来举到石破天眼前。\n
石破天睁眼一看，瞳孔瞬间放大，“啊”的一声叫出声来，对着那夫人说道：“这……这……这……这不是我，不是我！这是谁？”\n
那夫人吃了一惊。正在此时，门外传来小荷叫声：“夫人，大夫到了！”\n
那夫人急声道：“快请进来，平儿又发病说疯话了。”\n
一位白发大夫急匆匆走进来。方才路上小荷已经说了症状，他扫了眼石破天呆滞的模样，又跟夫人问了前情，随即走到床边，拿起石破天的手臂把脉。\n
不一会儿，又翻开他的眼皮细细查看。夫人和小荷在一旁忐忑不安，小荷心急口快，忍不住问道：“大夫，我少爷怎么样？”\n
大夫边忙边回道：“少镖头除了身体虚弱，看不出任何不妥之处。”随即对石破天说道：“少镖头，你还认得老朽吗？”\n
这大夫是城里有名的医生，跟这夫人一家几十年的老相识，遂有此一问。\n
石破天被铜镜中那张脸震惊之后，就一直朝天发呆，任由大夫折腾。大夫叫了几声才回过神来，冲大夫说道：“大夫，我没病，之前的事我记得清清楚楚。\n
医生我只认得贝大夫，他可厉害了，他还给我身上刻疤痕。可是现在我腿上疤痕又没了，我的脸也变了。大夫，你是不是比贝先生还厉害，会给人换脸？”\n
大夫皱紧眉头，追问一句，声音陡然拔高：“那你告诉我，你叫什么名字？家住何方？”\n
石破天张了张嘴，一股难以言喻的惶惑涌上心头。他看着镜中陌生的脸，又瞧瞧眼前焦急的妇人，一切似曾相识又似乎天翻地覆，实在想不通这其中关节，脱口而出道：\n
“我叫……狗杂种。”""",
        ),
    )

    def __init__(self, path: Path, downloads: Path | None = None):
        self.path = path.expanduser().resolve()
        self.downloads = (downloads or path).expanduser().resolve()
        self._revision_chapters = {}

    @staticmethod
    def initialize_downloads(path):
        path = Path(path).expanduser().resolve()
        path.parent.mkdir(parents=True, exist_ok=True)
        with closing(sqlite3.connect(path, timeout=10)) as db, db:
            books={r[1] for r in db.execute("PRAGMA table_info(books)")}
            chapters={r[1] for r in db.execute("PRAGMA table_info(chapters)")}
            if (books and books!={"id","title"}) or (chapters and chapters!={"id","book_id","chapter_index","title","body","chapter_number"}):
                raise ValueError("下载书库需要使用独立 SQLite 文件，不能覆盖阅读器数据库")
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript("""
                CREATE TABLE IF NOT EXISTS books(id TEXT PRIMARY KEY,title TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS chapters(id TEXT PRIMARY KEY,book_id TEXT NOT NULL,
                    chapter_index INTEGER NOT NULL,title TEXT NOT NULL,body TEXT NOT NULL,chapter_number INTEGER NOT NULL);
                CREATE INDEX IF NOT EXISTS chapters_book ON chapters(book_id,chapter_index);
            """)
        return path

    @classmethod
    def seed_demo_if_empty(cls, path):
        """Seed a tiny offline fixture for a brand-new web workbench library."""
        path = cls.initialize_downloads(path)
        with closing(sqlite3.connect(path, timeout=10)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            if db.execute("SELECT 1 FROM books LIMIT 1").fetchone():
                db.commit()
                return False
            db.execute(
                "INSERT OR IGNORE INTO books(id,title) VALUES(?,?)",
                (cls.DEMO_BOOK_ID, cls.DEMO_BOOK_TITLE),
            )
            db.executemany(
                """INSERT INTO chapters(
                    id,book_id,chapter_index,title,body,chapter_number
                ) VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO NOTHING""",
                [
                    (
                        chapter_id,
                        cls.DEMO_BOOK_ID,
                        chapter_index,
                        title,
                        body,
                        chapter_number,
                    )
                    for chapter_id, chapter_index, chapter_number, title, body
                    in cls.DEMO_CHAPTERS
                ],
            )
            db.commit()
        return True

    def import_chapters(self, book, chapters):
        """Verify the entire selection before committing; never edit the reader DB."""
        if not chapters or len(chapters) > 2000:
            raise ValueError("每次可拉取 1–2000 个章节，请填写测试范围")
        prepared = []
        seen = set()
        for row in chapters:
            text = row["canonical_text"]
            if (row["book_id"] != book["id"] or row["id"] in seen or
                not isinstance(text,str) or not text.strip() or len(text)>1_000_000 or
                canonical_text(text) != text or digest(text) != row["source_sha256"] or
                self._revision(row,text) != row["current_revision"]):
                raise ValueError("服务器章节身份、原文或版本校验失败，本地书库未改动")
            seen.add(row["id"])
            prepared.append((row["id"],book["id"],row["chapter_index"],row["title"],text,row["chapter_number"]))
        self.initialize_downloads(self.downloads)
        with closing(sqlite3.connect(self.downloads,timeout=10)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            for row in prepared:
                owner=db.execute("SELECT book_id FROM chapters WHERE id=?",(row[0],)).fetchone()
                if owner and owner[0]!=book["id"]:
                    raise ValueError("章节 ID 与本地其他书籍冲突，本地书库未改动")
            db.execute("INSERT INTO books VALUES(?,?) ON CONFLICT(id) DO UPDATE SET title=excluded.title",(book["id"],book["title"]))
            db.executemany("""INSERT INTO chapters VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET
                chapter_index=excluded.chapter_index,title=excluded.title,body=excluded.body,chapter_number=excluded.chapter_number""",prepared)
        return {"book_id":book["id"],"title":book["title"],"imported":len(prepared)}

    @staticmethod
    def _revision(row, text):
        return digest(
            f"{row['id']}:{digest(text)}:reader-canonical+OpenCC-t2s-v1:reader-sentence-bounded160-v1"
        )

    def _db(self):
        if not self.path.is_file():
            raise FileNotFoundError(f"本地书库不存在: {self.path}")
        if self.path == self.downloads or not self.downloads.is_file():
            db = sqlite3.connect(self.path.as_uri() + "?mode=ro", uri=True)
        else:
            db=sqlite3.connect(":memory:",uri=True)
            db.execute("ATTACH DATABASE ? AS reader",(self.path.as_uri()+"?mode=ro",))
            db.execute("ATTACH DATABASE ? AS downloaded",(self.downloads.as_uri()+"?mode=ro",))
            db.executescript("""
                CREATE TEMP VIEW books AS SELECT id,title FROM downloaded.books UNION ALL
                    SELECT id,title FROM reader.books b WHERE NOT EXISTS(SELECT 1 FROM downloaded.books d WHERE d.id=b.id);
                CREATE TEMP VIEW chapters AS SELECT id,book_id,chapter_index,title,body,chapter_number FROM downloaded.chapters UNION ALL
                    SELECT id,book_id,chapter_index,title,body,NULL AS chapter_number FROM reader.chapters c
                    WHERE NOT EXISTS(SELECT 1 FROM downloaded.chapters d WHERE d.id=c.id);
            """)
        db.row_factory = sqlite3.Row
        return db

    def _book(self, db, book_id):
        row = db.execute("SELECT id,title FROM books WHERE id=?", (book_id,)).fetchone()
        if not row:
            raise KeyError("书籍不存在")
        return row

    def _chapter(self, row, book_title):
        text = canonical_text(row["body"])
        revision = self._revision(row, text)
        self._revision_chapters[revision] = row["id"]
        offsets = [0]
        for char in text:
            offsets.append(offsets[-1] + utf16_len(char))
        segments = []
        for sentence_index, (a, b) in enumerate(sentence_spans(text)):
            for start, end in bounded_spans(text, a, b):
                original = text[start:end]
                # The server applies OpenCC after receipt.  Keep local payloads
                # deterministic and independent of installed Python packages.
                spoken = re.sub(r"\s+", " ", original).strip()
                if not spoken:
                    continue
                segments.append(
                    {
                        "id": digest(f"{revision}:{offsets[start]}:{offsets[end]}"),
                        "revision_id": revision,
                        "segment_index": len(segments),
                        "sentence_index": sentence_index,
                        "sentence_start_utf16": offsets[a],
                        "sentence_end_utf16": offsets[b],
                        "start_utf16": offsets[start],
                        "end_utf16": offsets[end],
                        "original_text": original,
                        "spoken_text": spoken,
                    }
                )
        return {
            "id": row["id"],
            "book_id": row["book_id"],
            "book_title": book_title,
            "chapter_index": row["chapter_index"],
            "chapter_number": row["chapter_number"] if "chapter_number" in row.keys() and row["chapter_number"] is not None else chapter_number(row["title"], row["chapter_index"]),
            "title": row["title"],
            "current_revision": revision,
            "canonical_text": text,
            "source_sha256": digest(text),
            "segments": segments,
        }

    def books(self):
        with closing(self._db()) as db:
            return [
                {
                    **dict(row),
                    "chapters": db.execute(
                        "SELECT count(*) FROM chapters WHERE book_id=?", (row["id"],)
                    ).fetchone()[0],
                }
                for row in db.execute("SELECT id,title FROM books ORDER BY title")
            ]

    def chapters(self, book_id, query="", offset=0, limit=100):
        if offset < 0 or not 1 <= limit <= 500:
            raise ValueError("目录分页参数无效")
        with closing(self._db()) as db:
            book = self._book(db, book_id)
            where = "book_id=? AND (?='' OR title LIKE ? OR CAST(chapter_index+1 AS TEXT)=?)"
            args = (book_id, query, f"%{query}%", query)
            rows = db.execute(
                f"SELECT * FROM chapters WHERE {where} ORDER BY chapter_index,id LIMIT ? OFFSET ?",
                args + (limit, offset),
            ).fetchall()
            items = []
            for row in rows:
                item = self._chapter(row, book["title"])
                items.append(
                    {
                        k: item[k]
                        for k in (
                            "id",
                            "title",
                            "chapter_number",
                            "chapter_index",
                            "current_revision",
                        )
                    }
                    | {
                        "characters": len(item["canonical_text"]),
                        "segments": len(item["segments"]),
                        "same_number_order": 1,
                        "artifacts": [],
                    }
                )
            number_column = "chapter_number" if any(
                field[1] == "chapter_number" for field in db.execute("PRAGMA table_info(chapters)")
            ) else "NULL AS chapter_number"
            headings = [
                dict(r) | {"number": r["chapter_number"] if "chapter_number" in r.keys() and r["chapter_number"] is not None else chapter_number(r["title"], r["chapter_index"])}
                for r in db.execute(
                    f"SELECT id,title,chapter_index,{number_column} FROM chapters WHERE book_id=?",
                    (book_id,),
                )
            ]
            for item in items:
                item["same_number_order"] = 1 + sum(
                    x["number"] == item["chapter_number"]
                    and (x["chapter_index"], x["id"])
                    < (item["chapter_index"], item["id"])
                    for x in headings
                )
            total = db.execute(
                f"SELECT count(*) FROM chapters WHERE {where}", args
            ).fetchone()[0]
            return {"items": items, "total": total}

    def resolve(self, book_id, expression="", chapter_ids=None):
        with closing(self._db()) as db:
            book = self._book(db, book_id)
            rows = [
                dict(row)
                | {"chapter_number": row["chapter_number"] if "chapter_number" in row.keys() and row["chapter_number"] is not None else chapter_number(row["title"], row["chapter_index"])}
                for row in db.execute(
                    "SELECT * FROM chapters WHERE book_id=? ORDER BY chapter_index,id",
                    (book_id,),
                )
            ]
        selected, ambiguous, errors = set(), [], []
        if chapter_ids is not None:
            available = {r["id"] for r in rows}
            if not chapter_ids or any(x not in available for x in chapter_ids):
                raise ValueError("章节 ID 为空、不存在或属于其他书籍")
            selected.update(chapter_ids)
        else:
            if not expression.strip():
                raise ValueError("请选择章节或输入章号")
            for term in re.split(r"[,，\s]+", expression.strip()):
                match = re.fullmatch(r"(\d+)(?:\s*-\s*(\d+))?", term)
                if not match:
                    errors.append(term)
                    continue
                first, last = int(match[1]), int(match[2] or match[1])
                if last < first or last - first > 10000:
                    errors.append(term)
                    continue
                found = [r for r in rows if first <= r["chapter_number"] <= last]
                missing = sorted(
                    set(range(first, last + 1)) - {r["chapter_number"] for r in found}
                )
                if last < first or missing:
                    errors.append({"term": term, "missing": missing})
                    continue
                if not match[2] and len(found) > 1:
                    ambiguous.append(
                        {
                            "number": first,
                            "candidates": [
                                {
                                    k: r[k]
                                    for k in (
                                        "id",
                                        "title",
                                        "chapter_index",
                                        "chapter_number",
                                    )
                                }
                                for r in found
                            ],
                        }
                    )
                else:
                    selected.update(r["id"] for r in found)
        if errors:
            raise ValueError(f"章节选择含无效项: {errors}")
        chosen = [self._chapter(r, book["title"]) for r in rows if r["id"] in selected]
        return {
            "chapter_ids": [r["id"] for r in chosen],
            "chapters": chosen,
            "ambiguous": ambiguous,
        }

    def revisions(self, revision_id):
        with closing(self._db()) as db:
            row = db.execute(
                "SELECT * FROM chapters WHERE id=?",
                (self._revision_chapters.get(revision_id),),
            ).fetchone()
            if not row:
                for candidate in db.execute("SELECT * FROM chapters"):
                    if (
                        self._revision(candidate, canonical_text(candidate["body"]))
                        == revision_id
                    ):
                        row = candidate
                        break
                if row is None:
                    raise KeyError("原文版本不存在")
            item = self._chapter(row, self._book(db, row["book_id"])["title"])
            if item["current_revision"] != revision_id:
                raise KeyError("原文版本不存在")
            return {
                "id": revision_id,
                "canonical_text": item["canonical_text"],
                "segments": item["segments"],
                "source_sha256": item["source_sha256"],
            }

    def payload(self, book_id, chapter_ids):
        with closing(self._db()) as db:
            book = self._book(db, book_id)
            wanted = set(chapter_ids)
            rows = [
                self._chapter(row, book["title"])
                for row in db.execute(
                    "SELECT * FROM chapters WHERE book_id=? ORDER BY chapter_index,id",
                    (book_id,),
                )
                if row["id"] in wanted
            ]
        if len(rows) != len(wanted):
            raise ValueError("提交的章节不属于本地书库")
        return rows

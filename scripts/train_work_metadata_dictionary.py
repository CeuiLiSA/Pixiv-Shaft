"""Build the App's v1 Zstd dictionary from reproducible synthetic model samples.

Run with Python 3.14 and libzstd 1.5.7 using the standard-library compression.zstd module.
The corpus uses invented IDs, authors and titles. It contains no device exports.
Existing snapshots depend on the exact dictionary bytes. Verify an existing file
or recreate a missing one. Future dictionaries must use a new version and path.
"""
import hashlib
import json
import random
from compression import zstd
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "app/src/main/assets/work_metadata/dictionary-1.zdict"


def samples():
    rng = random.Random(554)
    topics = (
        ("風景", "landscape"), ("オリジナル", "original"), ("創作", "original work"),
        ("イラスト", "illustration"), ("漫画", "manga"), ("小説", "novel"),
        ("夜空", "night sky"), ("猫", "cat"), ("水彩", "watercolor"),
        ("日常", "daily life"), ("幻想", "fantasy"), ("夏", "summer"),
    )
    for index in range(2400):
        work_id = 100_000_000 + index
        date_path = f"202{rng.randrange(1, 7)}/{rng.randrange(1, 13):02}/"
        date_path += f"{rng.randrange(1, 29):02}/{rng.randrange(24):02}/{rng.randrange(60):02}/{rng.randrange(60):02}/"
        preview = "https://i.pximg.net/c/600x600/img-master/img/" + date_path
        original = "https://i.pximg.net/img-original/img/" + date_path
        title, translated = rng.choice(topics)
        tags = [dict(name=tag, translated_name=name) for tag, name in rng.sample(topics, rng.randrange(2, 8))]
        # Slim download records and fuller list/detail models both occur on device.
        detailed = index % 3 != 0
        work = dict(
            id=work_id,
            title=f"{title} {rng.randrange(1, 999)} / {translated.title()}",
            user=dict(id=2_000_000 + index // 6, name=f"Sample Artist {index // 6}"),
            tags=tags,
            create_date=date_path[:10].replace("/", "-") + "T14:25:31+09:00",
            x_restrict=rng.choice((0, 0, 0, 1)),
        )
        if detailed:
            work["caption"] = f"{title}の習作。<br />An original practice piece about {translated}."
            work["user"]["account"] = f"sample_artist_{index // 6}"
            work["total_view"] = rng.randrange(10, 90000)
            work["total_bookmarks"] = rng.randrange(9000)
            work["visible"] = True
        if index % 7 == 0:
            work["novel_ai_type"] = rng.randrange(1, 3)
            work["text_length"] = rng.randrange(900, 32000)
            work["page_count"] = rng.randrange(1, 80)
            work["series"] = dict(id=8_000_000 + index // 6, title=f"{title} series")
            prefix = "https://i.pximg.net/c/600x600/novel-cover-master/img/" + date_path
            work["image_urls"] = dict(medium=f"{prefix}{work_id}_master1200.jpg")
        else:
            work["type"] = rng.choice(("illust", "illust", "manga", "ugoira"))
            work["illust_ai_type"] = rng.randrange(1, 3)
            work["width"], work["height"] = rng.choice(((1000, 1500), (2048, 2048), (1920, 1080)))
            pages = rng.choice((1, 1, 1, 3, 5, 12, 27))
            work["page_count"] = pages
            thumb = f"{preview}{work_id}_p0_master1200.jpg"
            work["image_urls"] = dict(square_medium=thumb, medium=thumb, large=thumb)
            work["meta_single_page"] = dict(original_image_url=f"{original}{work_id}_p0.png")
            work["meta_pages"] = [
                dict(image_urls=dict(original=f"{original if detailed or page == 0 else ''}{work_id}_p{page}.png"))
                for page in range(pages)
            ] if pages > 1 else []
        yield json.dumps(work, ensure_ascii=False, separators=(",", ":")).encode()


if __name__ == "__main__":
    dictionary = zstd.train_dict(samples(), 16 * 1024).dict_content
    if hashlib.sha256(dictionary).hexdigest() != "b7044d06596dd55c8ae6c295d936096bd5efa3c778db059a1b68add0b714466c":
        raise SystemExit(f"Unexpected dictionary bytes with libzstd {zstd.zstd_version}. Expected libzstd 1.5.7.")
    if OUT.exists():
        if OUT.read_bytes() != dictionary:
            raise SystemExit(f"Refusing to overwrite a different dictionary at {OUT}")
        print(f"Verified {OUT.name} ({len(dictionary)} bytes)")
    else:
        OUT.parent.mkdir(parents=True, exist_ok=True)
        with OUT.open("xb") as output:
            output.write(dictionary)
        print(f"Created {OUT.name} ({len(dictionary)} bytes)")

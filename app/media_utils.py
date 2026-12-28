import os
import re
import sys
import shutil
import hashlib
import logging
import subprocess
import json
from pathlib import Path
from typing import Optional, Tuple, List, Dict, Any

from telethon.tl import types
from .config import THUMBS_DIR

logger = logging.getLogger("media_utils")
THUMBS_DIR.mkdir(parents=True, exist_ok=True)


def _find_media_binary(name: str) -> Optional[str]:
    """Resolves ffmpeg/ffprobe on macOS, Linux, and Windows (including bundled/WinGet paths)."""
    found = shutil.which(name) or (shutil.which(f"{name}.exe") if os.name == "nt" else None)
    if found:
        return found

    candidates: List[Path] = []
    meipass = getattr(sys, "_MEIPASS", None)
    exe_dir = Path(sys.executable).resolve().parent if getattr(sys, "executable", None) else None
    exe_name = f"{name}.exe" if os.name == "nt" else name

    if meipass:
        candidates.extend([Path(meipass) / exe_name, Path(meipass) / "bin" / exe_name])
    if exe_dir:
        candidates.extend([exe_dir / exe_name, exe_dir / "bin" / exe_name])

    if os.name == "nt":
        local_app = os.getenv("LOCALAPPDATA", "")
        if local_app:
            candidates.extend([
                Path(local_app) / "Microsoft" / "WinGet" / "Links" / exe_name,
                Path(local_app) / "Programs" / "ffmpeg" / "bin" / exe_name,
            ])
        candidates.extend([
            Path(r"C:\ffmpeg\bin") / exe_name,
            Path(r"C:\Program Files\ffmpeg\bin") / exe_name,
        ])
    else:
        candidates.extend([
            Path("/opt/homebrew/bin") / name,
            Path("/usr/local/bin") / name,
        ])

    for c in candidates:
        try:
            if c.exists() and c.is_file():
                return str(c)
        except OSError:
            continue
    return None


FFMPEG_PATH = _find_media_binary("ffmpeg")
FFPROBE_PATH = _find_media_binary("ffprobe")

VIDEO_EXTENSIONS = {".mp4", ".mkv", ".mov", ".avi", ".webm", ".flv", ".m4v", ".3gp", ".wmv", ".ts"}
AUDIO_EXTENSIONS = {
    ".mp3", ".m4a", ".flac", ".wav", ".ogg", ".opus", ".aac", ".wma",
    ".aiff", ".aif", ".alac", ".ape", ".wv",
}
PHOTO_EXTENSIONS = {".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp"}

AUDIO_MIME_TYPES = {
    ".mp3": "audio/mpeg",
    ".m4a": "audio/mp4",
    ".alac": "audio/mp4",
    ".aac": "audio/aac",
    ".flac": "audio/flac",
    ".wav": "audio/wav",
    ".ogg": "audio/ogg",
    ".opus": "audio/opus",
    ".wma": "audio/x-ms-wma",
    ".aiff": "audio/aiff",
    ".aif": "audio/aiff",
    ".ape": "audio/x-ape",
    ".wv": "audio/wavpack",
}

def detect_media_type(filename: str, explicit_type: str = "auto") -> str:
    """Detects whether a file should be treated as video, audio, photo, or document."""
    if explicit_type and explicit_type != "auto":
        return explicit_type

    ext = Path(filename).suffix.lower()
    if ext in VIDEO_EXTENSIONS:
        return "video"
    if ext in AUDIO_EXTENSIONS:
        return "audio"
    if ext in PHOTO_EXTENSIONS:
        return "photo"
    return "document"

def check_mp4_faststart(file_path: str) -> bool:
    """
    Checks if an MP4/MOV file has the 'moov' atom before the 'mdat' atom.
    If 'moov' is before 'mdat', streaming can begin immediately.
    """
    try:
        with open(file_path, "rb") as f:
            while True:
                header = f.read(8)
                if len(header) < 8:
                    return False
                size = int.from_bytes(header[:4], "big")
                tag = header[4:8]
                if tag == b"moov":
                    return True
                if tag == b"mdat":
                    return False
                if size == 1:
                    size = int.from_bytes(f.read(8), "big")
                    f.seek(size - 16, os.SEEK_CUR)
                elif size > 8:
                    f.seek(size - 8, os.SEEK_CUR)
                else:
                    return False
    except Exception as e:
        logger.debug(f"Faststart check error: {e}")
        return False

def ensure_mp4_faststart(file_path: str) -> str:
    """
    If the file is MP4/MOV and not already faststart, remuxes moov atom to the beginning
    with ffmpeg -movflags +faststart without re-encoding (instant streamable).
    """
    ext = Path(file_path).suffix.lower()
    if ext not in (".mp4", ".mov", ".m4v") or not FFMPEG_PATH:
        return file_path

    if check_mp4_faststart(file_path):
        return file_path

    logger.info(f"Optimizing video for streaming (moving index to start of file): {file_path}")
    temp_output = f"{file_path}.faststart{ext}"
    try:
        cmd = [
            FFMPEG_PATH,
            "-y",
            "-i", file_path,
            "-c", "copy",
            "-movflags", "+faststart",
            temp_output
        ]
        res = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=120)
        if res.returncode == 0 and os.path.exists(temp_output) and os.path.getsize(temp_output) > 0:
            os.replace(temp_output, file_path)
            logger.info("Faststart optimization complete.")
            return file_path
    except Exception as e:
        logger.warning(f"Failed to apply faststart to {file_path}: {e}")
    finally:
        if os.path.exists(temp_output):
            try:
                os.unlink(temp_output)
            except Exception:
                pass

    return file_path

def get_video_metadata(file_path: str) -> Dict[str, Any]:
    """Extracts duration, width, and height of a video file."""
    # 1. Try ffprobe first
    if FFPROBE_PATH and os.path.exists(file_path):
        try:
            cmd = [
                FFPROBE_PATH,
                "-v", "error",
                "-show_entries", "stream=width,height,duration:format=duration",
                "-of", "json",
                file_path
            ]
            res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=10)
            if res.returncode == 0:
                data = json.loads(res.stdout)
                streams = data.get("streams", [])
                format_info = data.get("format", {})
                duration = 0
                width = 0
                height = 0

                for s in streams:
                    if "width" in s and "height" in s and width == 0:
                        width = int(s["width"])
                        height = int(s["height"])
                    if "duration" in s and s["duration"]:
                        try:
                            duration = int(float(s["duration"]))
                        except (ValueError, TypeError):
                            pass

                if duration == 0 and format_info.get("duration"):
                    try:
                        duration = int(float(format_info["duration"]))
                    except (ValueError, TypeError):
                        pass

                if width > 0 and height > 0:
                    return {"width": width, "height": height, "duration": max(1, duration)}
        except Exception as e:
            logger.debug(f"ffprobe extraction error: {e}")

    # 2. Try hachoir
    try:
        from hachoir.parser import createParser
        from hachoir.metadata import extractMetadata

        parser = createParser(file_path)
        if parser:
            with parser:
                metadata = extractMetadata(parser)
                if metadata:
                    w = metadata.get("width") if metadata.has("width") else 1280
                    h = metadata.get("height") if metadata.has("height") else 720
                    duration = int(metadata.get("duration").seconds) if metadata.has("duration") else 1
                    return {"width": int(w), "height": int(h), "duration": max(1, duration)}
    except Exception as e:
        logger.debug(f"hachoir extraction error: {e}")

    return {"width": 1280, "height": 720, "duration": 1}

def get_audio_metadata(file_path: str) -> Dict[str, Any]:
    """Extracts duration, performer/artist, and title from an audio file (ffprobe first, hachoir fallback)."""
    title = None
    performer = None
    duration = 0

    if FFPROBE_PATH and os.path.exists(file_path):
        try:
            cmd = [
                FFPROBE_PATH,
                "-v", "error",
                "-show_entries", "format=duration:format_tags=title,artist,performer,album_artist",
                "-of", "json",
                file_path,
            ]
            res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=10)
            if res.returncode == 0:
                fmt = json.loads(res.stdout).get("format", {})
                if fmt.get("duration"):
                    try:
                        duration = int(float(fmt["duration"]))
                    except (ValueError, TypeError):
                        pass
                raw_tags = fmt.get("tags") or {}
                tags = {str(k).lower(): str(v) for k, v in raw_tags.items() if v}
                title = tags.get("title") or title
                performer = tags.get("artist") or tags.get("performer") or tags.get("album_artist") or performer
        except Exception as e:
            logger.debug(f"ffprobe audio metadata error: {e}")

    if duration <= 0 or not title or not performer:
        try:
            from hachoir.parser import createParser
            from hachoir.metadata import extractMetadata

            parser = createParser(file_path)
            if parser:
                with parser:
                    metadata = extractMetadata(parser)
                    if metadata:
                        if not title and metadata.has("title"):
                            title = str(metadata.get("title"))
                        if not performer:
                            if metadata.has("author"):
                                performer = str(metadata.get("author"))
                            elif metadata.has("artist"):
                                performer = str(metadata.get("artist"))
                        if duration <= 0 and metadata.has("duration"):
                            duration = int(metadata.get("duration").seconds)
        except Exception as e:
            logger.debug(f"Audio metadata extraction error: {e}")

    return {
        "title": title or Path(file_path).stem,
        "performer": performer or "",
        "duration": max(0, duration)
    }

def generate_video_thumbnail(file_path: str) -> Optional[str]:
    """Generates a JPEG thumbnail from the 1-second mark of a video."""
    if not FFMPEG_PATH or not os.path.exists(file_path):
        return None

    safe_name = f"thumb_{Path(file_path).stem}_{os.path.getsize(file_path)}.jpg"
    thumb_path = THUMBS_DIR / safe_name
    if thumb_path.exists() and thumb_path.stat().st_size > 0:
        return str(thumb_path)

    try:
        cmd = [
            FFMPEG_PATH,
            "-y",
            "-ss", "00:00:01",
            "-i", file_path,
            "-vframes", "1",
            "-q:v", "3",
            "-vf", "scale=320:-1",
            str(thumb_path)
        ]
        res = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=15)
        if res.returncode == 0 and thumb_path.exists() and thumb_path.stat().st_size > 0:
            return str(thumb_path)
    except Exception as e:
        logger.debug(f"Thumbnail generation error: {e}")

    return None

def generate_image_thumbnail(file_path: str) -> Optional[str]:
    """Generates a JPEG thumbnail preview for an image using PIL."""
    if not os.path.exists(file_path):
        return None

    safe_name = f"thumb_img_{Path(file_path).stem}_{os.path.getsize(file_path)}.jpg"
    thumb_path = THUMBS_DIR / safe_name
    if thumb_path.exists() and thumb_path.stat().st_size > 0:
        return str(thumb_path)

    try:
        from PIL import Image
        with Image.open(file_path) as img:
            img = img.convert("RGB")
            img.thumbnail((320, 320))
            img.save(str(thumb_path), format="JPEG", quality=85)
            return str(thumb_path)
    except Exception as e:
        logger.debug(f"Image thumbnail generation error: {e}")
        return None

def get_image_metadata(file_path: str) -> Dict[str, int]:
    """Extracts width and height of an image."""
    try:
        from PIL import Image
        with Image.open(file_path) as img:
            return {"width": img.width, "height": img.height}
    except Exception as e:
        logger.debug(f"Image metadata extraction error: {e}")
        return {"width": 1920, "height": 1080}

def prepare_telegram_media_attributes(
    file_path: str,
    file_name: str,
    media_type: str = "auto",
    force_document: bool = False
) -> Tuple[List[Any], Optional[str], bool, str]:
    """
    Builds the exact Telegram DocumentAttributes for streamable media.
    Returns: (attributes_list, thumbnail_path, supports_streaming, mime_type)
    """
    m_type = detect_media_type(file_name, media_type)
    attributes = [types.DocumentAttributeFilename(file_name=file_name)]
    thumb_path = None
    supports_streaming = False
    mime_type = "application/octet-stream"

    if force_document or m_type == "document":
        return attributes, None, False, mime_type

    if m_type == "video":
        supports_streaming = True
        ext = Path(file_name).suffix.lower()
        if ext in (".mp4", ".mov", ".m4v"):
            mime_type = "video/mp4"
        elif ext == ".webm":
            mime_type = "video/webm"
        elif ext == ".mkv":
            mime_type = "video/x-matroska"
        else:
            mime_type = "video/mp4"
        meta = get_video_metadata(file_path)
        thumb_path = generate_video_thumbnail(file_path)

        video_attr = types.DocumentAttributeVideo(
            duration=meta["duration"],
            w=meta["width"],
            h=meta["height"],
            supports_streaming=True
        )
        attributes.append(video_attr)

    elif m_type == "audio":
        ext = Path(file_name).suffix.lower()
        mime_type = AUDIO_MIME_TYPES.get(ext, "audio/mpeg")
        meta = get_audio_metadata(file_path)
        audio_attr = types.DocumentAttributeAudio(
            duration=meta["duration"],
            title=meta["title"],
            performer=meta["performer"],
            voice=False
        )
        attributes.append(audio_attr)

    elif m_type == "photo":
        ext = Path(file_name).suffix.lower()
        if ext in (".jpg", ".jpeg"):
            mime_type = "image/jpeg"
        elif ext == ".png":
            mime_type = "image/png"
        elif ext == ".webp":
            mime_type = "image/webp"
        elif ext == ".gif":
            mime_type = "image/gif"
        else:
            mime_type = "image/jpeg"

        meta = get_image_metadata(file_path)
        thumb_path = generate_image_thumbnail(file_path)
        img_attr = types.DocumentAttributeImageSize(
            w=meta["width"],
            h=meta["height"]
        )
        attributes.append(img_attr)

    return attributes, thumb_path, supports_streaming, mime_type


FREE_TELEGRAM_SPLIT_BYTES = 1900 * 1024 * 1024  # ~1.90 GiB (safely below Telegram's 2,000 MiB Free limit)


def check_disk_space(path: Path, required_bytes: int) -> Tuple[bool, int]:
    """Returns (has_enough, free_bytes). Checks free space on the volume containing *path*."""
    import shutil as _shutil
    stat = _shutil.disk_usage(str(path))
    return stat.free >= required_bytes, stat.free


class StreamingBinarySplitter:
    """Incrementally writes incoming byte chunks directly into <= max_part_bytes sequential .partNNN files."""

    def __init__(self, original_name: str, expected_size: int, max_part_bytes: int, output_dir: Path):
        self.output_dir = Path(output_dir)
        self.output_dir.mkdir(parents=True, exist_ok=True)
        self.src_name = Path(original_name).name
        self.expected_size = max(0, int(expected_size))
        self.max_part_bytes = max(1, int(max_part_bytes))
        self.num_parts_est = max(1, (self.expected_size + self.max_part_bytes - 1) // self.max_part_bytes) if self.expected_size > 0 else 1
        self.parts: List[Dict[str, Any]] = []
        self._idx = 0
        self._part_name = ""
        self._part_path: Optional[Path] = None
        self._part_file = None
        self._written_in_part = 0
        self.total_written = 0

    def _open_next_part(self) -> None:
        self._idx += 1
        self._part_name = f"{self.src_name}.part{self._idx:03d}"
        self._part_path = self.output_dir / self._part_name
        self._part_file = open(self._part_path, "wb")
        self._written_in_part = 0

    def _close_current_part(self) -> None:
        if self._part_file is None:
            return
        self._part_file.close()
        self._part_file = None
        if self._part_path is not None and self._written_in_part > 0:
            actual_size = self._part_path.stat().st_size
            self.parts.append({
                "path": str(self._part_path),
                "file_name": self._part_name,
                "file_size": actual_size,
                "original_file_size": actual_size,
                "media_type": "document",
                "force_document": True,
                "part_index": self._idx,
                "total_parts": self.num_parts_est,
                "is_split": True,
                "is_split_binary": True,
                "source_name": self.src_name,
            })
        elif self._part_path is not None and self._part_path.exists():
            self._part_path.unlink()

    def write_chunk(self, chunk: bytes) -> None:
        if not chunk:
            return
        view = memoryview(chunk)
        offset = 0
        total_len = len(view)
        while offset < total_len:
            if self._part_file is None:
                self._open_next_part()
            remaining_in_part = self.max_part_bytes - self._written_in_part
            if remaining_in_part <= 0:
                self._close_current_part()
                continue
            take = min(remaining_in_part, total_len - offset)
            self._part_file.write(view[offset:offset + take])
            self._written_in_part += take
            self.total_written += take
            offset += take
            if self._written_in_part >= self.max_part_bytes:
                self._close_current_part()

    def finalize(self) -> List[Dict[str, Any]]:
        self._close_current_part()
        total_created = len(self.parts)
        for p in self.parts:
            p["total_parts"] = total_created
        return self.parts

    def abort(self) -> None:
        if self._part_file is not None:
            try:
                self._part_file.close()
            except OSError:
                pass
            self._part_file = None
        if self.output_dir.exists():
            shutil.rmtree(self.output_dir, ignore_errors=True)


def split_upload_stream_binary(
    file_obj,
    original_name: str,
    file_size: int,
    max_part_bytes: int,
    output_dir: Path,
) -> List[Dict[str, Any]]:
    """
    Streams a file-like object directly into binary split parts without writing the full file first.
    Cleans up partial outputs automatically if an error occurs.
    """
    splitter = StreamingBinarySplitter(original_name, file_size, max_part_bytes, output_dir)
    buf_size = 8 * 1024 * 1024
    try:
        while True:
            chunk = file_obj.read(buf_size)
            if not chunk:
                break
            splitter.write_chunk(chunk)
        return splitter.finalize()
    except Exception:
        splitter.abort()
        raise


def _probe_duration_and_size(file_path: str) -> Tuple[float, int]:
    """Returns (duration_seconds, byte_size) via ffprobe, or (0.0, os.path.getsize)."""
    actual_size = os.path.getsize(file_path) if os.path.exists(file_path) else 0
    if not FFPROBE_PATH or not os.path.exists(file_path):
        return 0.0, actual_size
    try:
        out = subprocess.check_output(
            [
                FFPROBE_PATH,
                "-v", "error",
                "-show_entries", "format=duration,size",
                "-of", "json",
                file_path,
            ],
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=20,
        )
        fmt = json.loads(out).get("format", {})
        dur = float(fmt.get("duration") or 0.0)
        sz = int(fmt.get("size") or actual_size)
        return dur, (sz if sz > 0 else actual_size)
    except Exception as e:
        logger.debug(f"ffprobe duration/size error for {file_path}: {e}")
        return 0.0, actual_size


def split_file_binary(
    file_path: str,
    max_part_bytes: int,
    output_dir: Path,
    original_name: Optional[str] = None,
) -> List[Dict[str, Any]]:
    """Splits any file into lossless sequential binary chunks (.part001, .part002, ...) <= max_part_bytes."""
    output_dir.mkdir(parents=True, exist_ok=True)
    src_name = Path(original_name or file_path).name
    total_size = os.path.getsize(file_path)
    num_parts = max(1, (total_size + max_part_bytes - 1) // max_part_bytes)
    buf_size = 8 * 1024 * 1024
    parts: List[Dict[str, Any]] = []

    with open(file_path, "rb") as src:
        for idx in range(1, num_parts + 1):
            part_name = f"{src_name}.part{idx:03d}"
            part_path = output_dir / part_name
            remaining = max_part_bytes
            written = 0
            with open(part_path, "wb") as dst:
                while remaining > 0:
                    chunk = src.read(min(buf_size, remaining))
                    if not chunk:
                        break
                    dst.write(chunk)
                    written += len(chunk)
                    remaining -= len(chunk)
            if written == 0:
                if part_path.exists():
                    part_path.unlink()
                break
            parts.append({
                "path": str(part_path),
                "file_name": part_name,
                "file_size": written,
                "original_file_size": written,
                "media_type": "document",
                "force_document": True,
                "part_index": idx,
                "total_parts": num_parts,
                "is_split": True,
                "is_split_binary": True,
                "source_name": src_name,
            })

    total_created = len(parts)
    for p in parts:
        p["total_parts"] = total_created
    return parts


def split_video_by_size(
    file_path: str,
    max_part_bytes: int,
    output_dir: Path,
    original_name: Optional[str] = None,
) -> Optional[List[Dict[str, Any]]]:
    """
    Splits a video into streamable MP4 segments (each <= max_part_bytes) without re-encoding.
    Returns None if ffmpeg/ffprobe cannot safely split the container so caller can fall back to binary split.
    """
    if not FFMPEG_PATH or not FFPROBE_PATH:
        return None
    total_dur, _ = _probe_duration_and_size(file_path)
    if total_dur <= 1.0:
        return None

    output_dir.mkdir(parents=True, exist_ok=True)
    src_name = Path(original_name or file_path).name
    stem = Path(src_name).stem
    soft_fs = max(64 * 1024, int(max_part_bytes * 0.88))
    cursor = 0.0
    temp_parts: List[Path] = []
    idx = 1

    try:
        while cursor < total_dur - 0.35 and idx <= 100:
            tmp_out = output_dir / f"seg_{idx:03d}.mp4"
            cmd = [
                FFMPEG_PATH,
                "-y",
                "-ss", f"{cursor:.3f}",
                "-i", file_path,
                "-c", "copy",
                "-fs", str(soft_fs),
                "-avoid_negative_ts", "make_zero",
                "-movflags", "+faststart",
                str(tmp_out),
            ]
            res = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=600)
            if res.returncode != 0 or not tmp_out.exists() or tmp_out.stat().st_size == 0:
                if tmp_out.exists():
                    tmp_out.unlink()
                # Clean small EOF (<0.8s) tail tolerance
                if idx > 1 and (total_dur - cursor) < 1.0:
                    break
                raise RuntimeError(res.stderr.decode(errors="ignore")[-200:])

            part_dur, part_size = _probe_duration_and_size(str(tmp_out))

            # If faststart/trailer pushed size over limit, trim duration explicitly and retry
            retry = 0
            cur_dur_cap = part_dur
            while part_size > max_part_bytes and cur_dur_cap > 0.8 and retry < 4:
                retry += 1
                cur_dur_cap *= 0.82
                trim_cmd = [
                    FFMPEG_PATH,
                    "-y",
                    "-ss", f"{cursor:.3f}",
                    "-i", file_path,
                    "-t", f"{cur_dur_cap:.3f}",
                    "-c", "copy",
                    "-avoid_negative_ts", "make_zero",
                    "-movflags", "+faststart",
                    str(tmp_out),
                ]
                t_res = subprocess.run(trim_cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=600)
                if t_res.returncode != 0 or not tmp_out.exists() or tmp_out.stat().st_size == 0:
                    raise RuntimeError("Trimmed video split segment failed")
                part_dur, part_size = _probe_duration_and_size(str(tmp_out))

            if part_size > max_part_bytes or part_dur < 0.25:
                raise RuntimeError(f"Segment {idx} size/duration out of bounds ({part_size} bytes, {part_dur}s)")

            temp_parts.append(tmp_out)
            cursor += part_dur
            idx += 1

        if not temp_parts:
            return None

        total_count = len(temp_parts)
        width = max(2, len(str(total_count)))
        result_parts: List[Dict[str, Any]] = []
        for i, t_path in enumerate(temp_parts, start=1):
            final_name = f"{stem}_part{i:0{width}d}of{total_count:0{width}d}.mp4"
            final_path = output_dir / final_name
            t_path.rename(final_path)
            sz = final_path.stat().st_size
            result_parts.append({
                "path": str(final_path),
                "file_name": final_name,
                "file_size": sz,
                "original_file_size": sz,
                "media_type": "video",
                "force_document": False,
                "part_index": i,
                "total_parts": total_count,
                "is_split": True,
                "is_split_binary": False,
                "source_name": src_name,
            })
        return result_parts
    except Exception as e:
        logger.warning(f"Video stream-copy split failed for {file_path}, falling back to binary split: {e}")
        for p in temp_parts:
            if p.exists():
                try:
                    p.unlink()
                except OSError:
                    pass
        seg_leftover = list(output_dir.glob("seg_*.mp4"))
        for p in seg_leftover:
            try:
                p.unlink()
            except OSError:
                pass
        return None


def split_audio_by_size(
    file_path: str,
    max_part_bytes: int,
    output_dir: Path,
    original_name: Optional[str] = None,
) -> Optional[List[Dict[str, Any]]]:
    """
    Splits an oversized audio file into sequential playable tracks (no re-encoding via ffmpeg -c copy)
    each <= max_part_bytes so Telegram's music player plays them back-to-back without joining.
    Returns None if ffmpeg/ffprobe cannot safely stream-copy the container so caller falls back to binary split.
    """
    if not FFMPEG_PATH or not FFPROBE_PATH:
        return None
    total_dur, total_size = _probe_duration_and_size(file_path)
    if total_dur <= 2.0 or total_size <= 0:
        return None

    output_dir.mkdir(parents=True, exist_ok=True)
    src_name = Path(original_name or file_path).name
    stem = Path(src_name).stem
    ext = Path(src_name).suffix.lower() or ".mp3"
    if ext not in (".mp3", ".m4a", ".flac", ".wav", ".ogg", ".opus", ".aac", ".aiff", ".aif"):
        return None

    # Estimate duration per segment conservatively (~90% of cap) and split with lossless stream copy
    target_ratio = max(0.05, min(0.95, (max_part_bytes * 0.88) / total_size))
    seg_dur = max(1.0, total_dur * target_ratio)
    cursor = 0.0
    temp_parts: List[Path] = []
    idx = 1

    try:
        while cursor < total_dur - 0.5 and idx <= 100:
            tmp_out = output_dir / f"aud_{idx:03d}{ext}"
            dur_cap = seg_dur
            retry = 0
            part_dur = 0.0
            part_size = 0
            while retry < 4:
                cmd = [
                    FFMPEG_PATH,
                    "-y",
                    "-ss", f"{cursor:.3f}",
                    "-i", file_path,
                    "-t", f"{dur_cap:.3f}",
                    "-vn",
                    "-c", "copy",
                    str(tmp_out),
                ]
                res = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=300)
                if res.returncode != 0 or not tmp_out.exists() or tmp_out.stat().st_size == 0:
                    raise RuntimeError(res.stderr.decode(errors="ignore")[-200:])
                part_dur, part_size = _probe_duration_and_size(str(tmp_out))
                if part_size <= max_part_bytes:
                    break
                retry += 1
                dur_cap *= 0.80

            if part_size > max_part_bytes or part_dur < 0.25:
                raise RuntimeError(f"Audio segment {idx} out of bounds ({part_size} bytes, {part_dur}s)")

            temp_parts.append(tmp_out)
            cursor += part_dur
            idx += 1

        if not temp_parts:
            return None

        total_count = len(temp_parts)
        width = max(2, len(str(total_count)))
        result_parts: List[Dict[str, Any]] = []
        for i, t_path in enumerate(temp_parts, start=1):
            final_name = f"{stem}_part{i:0{width}d}of{total_count:0{width}d}{ext}"
            final_path = output_dir / final_name
            t_path.rename(final_path)
            sz = final_path.stat().st_size
            result_parts.append({
                "path": str(final_path),
                "file_name": final_name,
                "file_size": sz,
                "original_file_size": sz,
                "media_type": "audio",
                "force_document": False,
                "part_index": i,
                "total_parts": total_count,
                "is_split": True,
                "is_split_binary": False,
                "source_name": src_name,
            })
        return result_parts
    except Exception as e:
        logger.warning(f"Audio stream-copy split failed for {file_path}, falling back to binary split: {e}")
        for p in temp_parts:
            p.unlink(missing_ok=True)
        for p in output_dir.glob(f"aud_*{ext}"):
            p.unlink(missing_ok=True)
        return None


def sha256_file(file_path: Path) -> str:
    h = hashlib.sha256()
    with open(file_path, "rb") as f:
        while chunk := f.read(4 * 1024 * 1024):
            h.update(chunk)
    return h.hexdigest()


def write_restore_info_file(
    source_name: str,
    binary_parts: List[Dict[str, Any]],
    output_dir: Path,
) -> Dict[str, Any]:
    """
    Creates <source_name>.RESTORE_INFO.txt with part order, byte sizes, SHA-256 checksums
    (per-part and whole-file), and copy-paste Mac/Linux/Windows join commands.
    """
    output_dir.mkdir(parents=True, exist_ok=True)
    clean_name = Path(source_name).name
    ordered = sorted(binary_parts, key=lambda p: int(p.get("part_index") or 0))
    joined_hasher = hashlib.sha256()
    total_bytes = 0
    part_lines: List[str] = []
    win_parts_expr: List[str] = []

    for p in ordered:
        p_path = Path(p["path"])
        p_name = p["file_name"]
        p_hash = hashlib.sha256()
        p_size = 0
        with open(p_path, "rb") as fp:
            while chunk := fp.read(4 * 1024 * 1024):
                p_hash.update(chunk)
                joined_hasher.update(chunk)
                p_size += len(chunk)
        total_bytes += p_size
        part_lines.append(f"PART {int(p['part_index']):03d} | {p_name} | {p_size} | {p_hash.hexdigest()}")
        win_parts_expr.append(f'"{p_name}"')

    joined_sha = joined_hasher.hexdigest()
    info_name = f"{clean_name}.RESTORE_INFO.txt"
    info_path = output_dir / info_name
    content = "\n".join([
        "Telegram Media Uploader — Split Archive Restore Info",
        f"ORIGINAL_NAME: {clean_name}",
        f"TOTAL_PARTS: {len(ordered)}",
        f"TOTAL_BYTES: {total_bytes}",
        f"JOINED_SHA256: {joined_sha}",
        "",
        "--- PARTS (ORDER | FILENAME | BYTES | SHA256) ---",
        *part_lines,
        "",
        "--- HOW TO JOIN MANUALLY (LOSSLESS) ---",
        f'macOS / Linux Terminal: cat "{clean_name}.part"* > "{clean_name}"',
        f'Windows CMD:            copy /b {"+".join(win_parts_expr)} "{clean_name}"',
        f'Verify SHA-256 (macOS): shasum -a 256 "{clean_name}"',
        f'Verify SHA-256 (Win):   certutil -hashfile "{clean_name}" SHA256',
        "",
        "Or open Telegram Uploader -> Join Split Parts (or run: python cli.py join <folder>).",
        "",
    ])
    info_path.write_text(content, encoding="utf-8")
    sz = info_path.stat().st_size
    return {
        "path": str(info_path),
        "file_name": info_name,
        "file_size": sz,
        "original_file_size": sz,
        "media_type": "document",
        "force_document": True,
        "is_restore_info": True,
        "joined_sha256": joined_sha,
        "source_name": clean_name,
    }


def parse_restore_info(info_path: Path) -> Dict[str, Any]:
    meta: Dict[str, Any] = {"original_name": "", "total_parts": 0, "total_bytes": 0, "joined_sha256": "", "parts": {}}
    if not info_path.exists():
        return meta
    for raw_line in info_path.read_text(encoding="utf-8", errors="ignore").splitlines():
        line = raw_line.strip()
        if line.startswith("ORIGINAL_NAME:"):
            meta["original_name"] = line.split(":", 1)[1].strip()
        elif line.startswith("TOTAL_PARTS:"):
            meta["total_parts"] = int(line.split(":", 1)[1].strip() or 0)
        elif line.startswith("TOTAL_BYTES:"):
            meta["total_bytes"] = int(line.split(":", 1)[1].strip() or 0)
        elif line.startswith("JOINED_SHA256:"):
            meta["joined_sha256"] = line.split(":", 1)[1].strip().lower()
        elif line.startswith("PART "):
            cols = [c.strip() for c in line.split("|")]
            if len(cols) >= 4:
                meta["parts"][cols[1]] = {"bytes": int(cols[2] or 0), "sha256": cols[3].lower()}
    return meta


_PART_NAME_RE = re.compile(r"^(?P<base>.+)\.part(?P<num>\d+)$", re.IGNORECASE)


def join_split_parts(
    part_paths: List[Path],
    output_path: Optional[Path] = None,
    restore_info_path: Optional[Path] = None,
) -> Dict[str, Any]:
    """
    Rebuilds the exact original file from sequential .part001, .part002, ... chunks.
    Verifies per-part and whole-file SHA-256 checksums if a .RESTORE_INFO.txt file is supplied
    or discovered beside the parts. Never deletes source part files.
    """
    matched = []
    discovered_info: Optional[Path] = restore_info_path
    for raw in part_paths:
        p = Path(raw)
        if not p.exists() or not p.is_file():
            continue
        if p.name.endswith(".RESTORE_INFO.txt") and discovered_info is None:
            discovered_info = p
            continue
        m = _PART_NAME_RE.match(p.name)
        if m:
            matched.append((int(m.group("num")), m.group("base"), p))

    if not matched:
        raise ValueError("No valid .part001 / .part002 files found to join.")

    matched.sort(key=lambda item: item[0])
    bases = {item[1] for item in matched}
    if len(bases) > 1:
        raise ValueError(f"Mixed split archives detected: {sorted(bases)}. Pick parts from one file at a time.")

    base_name = matched[0][1]
    expected_nums = list(range(1, len(matched) + 1))
    actual_nums = [item[0] for item in matched]
    if actual_nums != expected_nums:
        missing = sorted(set(range(1, max(actual_nums) + 1)) - set(actual_nums))
        raise ValueError(f"Missing part(s) for '{base_name}': {missing}. Download all parts in sequence first.")

    if discovered_info is None:
        candidate = matched[0][2].parent / f"{base_name}.RESTORE_INFO.txt"
        if candidate.exists():
            discovered_info = candidate

    meta = parse_restore_info(discovered_info) if discovered_info else {}
    if meta.get("total_parts") and meta["total_parts"] != len(matched):
        raise ValueError(
            f"Expected {meta['total_parts']} part(s) per RESTORE_INFO.txt, found {len(matched)}."
        )

    dest = Path(output_path) if output_path else (matched[0][2].parent / (meta.get("original_name") or base_name))
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp_dest = dest.with_suffix(dest.suffix + ".joining_tmp")

    joined_hasher = hashlib.sha256()
    total_bytes = 0
    try:
        with open(tmp_dest, "wb") as out_f:
            for _num, _base, part_file in matched:
                part_hasher = hashlib.sha256()
                with open(part_file, "rb") as in_f:
                    while chunk := in_f.read(8 * 1024 * 1024):
                        out_f.write(chunk)
                        part_hasher.update(chunk)
                        joined_hasher.update(chunk)
                        total_bytes += len(chunk)
                expected_part = (meta.get("parts") or {}).get(part_file.name)
                if expected_part and expected_part.get("sha256") and part_hasher.hexdigest() != expected_part["sha256"]:
                    raise ValueError(f"SHA-256 mismatch on {part_file.name} (file may be incomplete or corrupted).")

        final_sha = joined_hasher.hexdigest()
        expected_joined_sha = (meta.get("joined_sha256") or "").lower()
        verified = False
        if expected_joined_sha:
            if final_sha != expected_joined_sha:
                raise ValueError(
                    f"Joined SHA-256 mismatch! Expected {expected_joined_sha[:12]}..., got {final_sha[:12]}..."
                )
            verified = True

        os.replace(tmp_dest, dest)
        return {
            "output_path": str(dest),
            "file_name": dest.name,
            "total_bytes": total_bytes,
            "parts_count": len(matched),
            "sha256": final_sha,
            "verified": verified,
            "restore_info_used": bool(discovered_info),
        }
    except Exception:
        tmp_dest.unlink(missing_ok=True)
        raise


def prepare_upload_parts(
    file_path: str,
    original_name: str,
    max_part_bytes: int = FREE_TELEGRAM_SPLIT_BYTES,
    media_type: str = "auto",
    force_document: bool = False,
    split_work_dir: Optional[Path] = None,
    split_mode: str = "auto",
) -> List[Dict[str, Any]]:
    """
    Returns [single_item] if file_size <= max_part_bytes, otherwise splits the file into
    <= max_part_bytes segments (playable MP4 for video, playable tracks for audio in 'auto' mode,
    or lossless binary .partNNN with companion .RESTORE_INFO.txt).
    """
    src_size = os.path.getsize(file_path)
    if max_part_bytes <= 0 or src_size <= max_part_bytes:
        return [{
            "path": file_path,
            "file_name": original_name,
            "file_size": src_size,
            "original_file_size": src_size,
            "media_type": media_type,
            "force_document": force_document,
            "part_index": 1,
            "total_parts": 1,
            "is_split": False,
            "is_split_binary": False,
            "source_name": original_name,
        }]

    out_dir = split_work_dir or Path(file_path).parent
    detected = detect_media_type(original_name, media_type)
    if split_mode != "binary" and not force_document and detected == "video":
        video_parts = split_video_by_size(
            file_path=file_path,
            max_part_bytes=max_part_bytes,
            output_dir=out_dir,
            original_name=original_name,
        )
        if video_parts:
            return video_parts

    if split_mode != "binary" and not force_document and detected == "audio":
        audio_parts = split_audio_by_size(
            file_path=file_path,
            max_part_bytes=max_part_bytes,
            output_dir=out_dir,
            original_name=original_name,
        )
        if audio_parts:
            return audio_parts

    return split_file_binary(
        file_path=file_path,
        max_part_bytes=max_part_bytes,
        output_dir=out_dir,
        original_name=original_name,
    )

"""Kontrola nové verze: poslední Release na GitHubu (každou hodinu, ve webu i na klepnutí).

Do GitHubu jde jen anonymní dotaz na veřejné API (bez údajů o instalaci).
Vypnutí: HM_UPDATE_CHECK=0. Jiný repozitář (fork): HM_UPDATE_REPO=vlastník/název.

Automatická aktualizace: s HM_UPDATER_URL (HTTP API Watchtoweru vedle backendu, viz docker-compose.yml)
backend při nové verzi sám požádá Watchtower o výměnu kontejneru za nový image. Backend nemá přístup
k Dockeru – ten má jen Watchtower, jehož API je dostupné jen z localhostu a chráněné tokenem.
Vypnutí jen automatiky (upozornění zůstane): HM_AUTO_UPDATE=0.
"""
from __future__ import annotations

import asyncio
import logging
import os
import re
import time
from typing import Any

import aiohttp

from .version import VERSION

LOG = logging.getLogger(__name__)
INTERVAL = 3600
RETRY = 15 * 60
MIN_MANUAL = 60  # ruční kontrola nejvýš jednou za minutu


def parse(v: str | None) -> tuple[int, ...] | None:
    m = re.fullmatch(r"v?(\d+(?:\.\d+)*)", (v or "").strip())
    return tuple(int(x) for x in m.group(1).split(".")) if m else None


class UpdateChecker:
    def __init__(self, publish: Any = None) -> None:
        self.publish = publish
        self.repo = os.environ.get("HM_UPDATE_REPO", "tlkounev/homemote")
        self.enabled = os.environ.get("HM_UPDATE_CHECK", "1").lower() not in ("0", "false", "no")
        self.latest: str | None = None
        self.url: str | None = None
        self.checked: float | None = None
        self.error: str | None = None
        self._task: asyncio.Task | None = None
        self.updater_url = os.environ.get("HM_UPDATER_URL", "").rstrip("/")
        self.updater_token = os.environ.get("HM_UPDATER_TOKEN", "")
        self.container = os.environ.get("HM_CONTAINER", "homemote-backend")
        self.auto = bool(self.updater_url) and os.environ.get("HM_AUTO_UPDATE", "1").lower() not in ("0", "false", "no")
        self.updating: str | None = None   # verze, na kterou se právě aktualizuje
        self.update_error: str | None = None
        self._update_asked: float = 0.0

    def status(self) -> dict[str, Any]:
        cur, new = parse(VERSION), parse(self.latest)
        return {
            "current": VERSION,
            "latest": self.latest,
            "update": bool(cur and new and new > cur),
            "url": self.url,
            "checked": self.checked,
            "enabled": self.enabled,
            "error": self.error,
            "repo": self.repo,
            "auto": self.auto,
            "updating": self.updating,
            "update_error": self.update_error,
        }

    def start(self) -> None:
        if self.enabled:
            self._task = asyncio.create_task(self._loop())

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()

    async def _loop(self) -> None:
        await asyncio.sleep(20)  # nezdržovat start
        while True:
            ok = await self.check()
            await asyncio.sleep(INTERVAL if ok else RETRY)

    async def check_now(self) -> dict[str, Any]:
        """Kontrola na žádost z webu (klepnutí na verzi); častěji než jednou za minutu se neptá."""
        if not self.checked or time.time() - self.checked >= MIN_MANUAL:
            await self.check()
        return self.status()

    async def check(self) -> bool:
        before = (self.latest, self.error)
        try:
            timeout = aiohttp.ClientTimeout(total=20)
            headers = {"Accept": "application/vnd.github+json", "User-Agent": f"homemote/{VERSION}"}
            async with aiohttp.ClientSession(timeout=timeout, headers=headers) as s:
                async with s.get(f"https://api.github.com/repos/{self.repo}/releases/latest") as r:
                    if r.status != 200:
                        raise RuntimeError(f"GitHub HTTP {r.status}")
                    data = await r.json()
            tag = str(data.get("tag_name") or "")
            if not parse(tag):
                raise RuntimeError(f"neznámý formát verze: {tag!r}")
            self.latest, self.url, self.error = tag.lstrip("v"), data.get("html_url"), None
            ok = True
        except Exception as exc:  # noqa: BLE001 – kontrola verze nesmí nic shodit
            self.error = str(exc) or exc.__class__.__name__
            LOG.info("Kontrola nové verze selhala: %s", self.error)
            ok = False
        self.checked = time.time()
        if ok and self.auto and self.status()["update"]:
            await self._request_update()
        if (self.latest, self.error) != before:
            st = self.status()
            if st["update"]:
                LOG.info("Je dostupná nová verze %s (běží %s): %s", self.latest, VERSION, self.url)
            if self.publish:
                try:
                    self.publish({"type": "update", "update": st})
                except Exception:  # noqa: BLE001
                    pass
        return ok

    async def _request_update(self) -> None:
        """Požádá Watchtower o aktualizaci Homemote (nejvýš jednou za 30 min, kdyby se výměna nepovedla)."""
        if time.time() - self._update_asked < 1800:
            return
        self._update_asked = time.time()
        url = f"{self.updater_url}/v1/update?container={self.container}&async=true"
        try:
            timeout = aiohttp.ClientTimeout(total=20)
            headers = {"Authorization": f"Bearer {self.updater_token}"}
            async with aiohttp.ClientSession(timeout=timeout) as s:
                async with s.post(url, headers=headers) as r:
                    if r.status not in (200, 202):
                        raise RuntimeError(f"Watchtower HTTP {r.status}: {(await r.text())[:200]}")
            self.updating, self.update_error = self.latest, None
            LOG.info("Automatická aktualizace: Watchtower vymění backend za verzi %s", self.latest)
        except Exception as exc:  # noqa: BLE001
            self.updating, self.update_error = None, str(exc) or exc.__class__.__name__
            LOG.warning("Automatická aktualizace selhala: %s", self.update_error)
        if self.publish:
            try:
                self.publish({"type": "update", "update": self.status()})
            except Exception:  # noqa: BLE001
                pass

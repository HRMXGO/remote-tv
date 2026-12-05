"""Router app catalog: single-flight refresh and catalog aliases."""
from __future__ import annotations

import asyncio

import pytest

import _tv_sim  # noqa: F401  (fixes sys.path)

from remotetv.core.config import Config
from remotetv.core.router import Catalog
from remotetv.interfaces import AppInfo

pytestmark = pytest.mark.asyncio

PRIME = "3201910019365"


class SlowDriver:
    def __init__(self, apps: list[AppInfo], delay: float = 0.05) -> None:
        self.apps, self.delay, self.calls = apps, delay, 0

    async def list_apps(self):
        self.calls += 1
        await asyncio.sleep(self.delay)
        return list(self.apps)


async def test_concurrent_refreshes_share_one_listing():
    drv = SlowDriver([AppInfo("111299001912", "YouTube")])
    cat = Catalog(Config())
    await asyncio.gather(cat.refresh(drv), cat.refresh(drv), cat.refresh(drv))
    assert drv.calls == 1 and cat.loaded
    await cat.refresh(drv)                                 # a later refresh lists again
    assert drv.calls == 2


async def test_cancelled_caller_does_not_cancel_the_shared_refresh():
    drv = SlowDriver([AppInfo("111299001912", "YouTube")], delay=0.1)
    cat = Catalog(Config())
    first = asyncio.ensure_future(cat.refresh(drv))
    await asyncio.sleep(0.01)
    first.cancel()
    await cat.refresh(drv)                                 # joins the still-running listing
    assert drv.calls == 1 and cat.loaded


async def test_catalog_aliases_resolve_for_installed_apps_only():
    drv = SlowDriver([AppInfo(PRIME, "Prime Video"), AppInfo("111299001912", "YouTube")])
    cat = Catalog(Config())
    await cat.refresh(drv)
    assert cat.resolve("amazon") == PRIME and cat.resolve("you tube") == "111299001912"
    assert cat.resolve("hbo") is None                      # Max is not installed


async def test_failed_listing_falls_back_to_default_apps():
    class Down:
        async def list_apps(self):
            raise TimeoutError()
    cat = Catalog(Config())
    await cat.refresh(Down())
    assert not cat.loaded and cat.apps                     # defaults, retried on next use

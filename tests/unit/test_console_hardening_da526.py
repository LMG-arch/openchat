"""Web 控制台传输层错误分类、路径编码与组件生命周期加固守卫（D-A-526）。"""

from __future__ import annotations

import json
import shutil
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
CLIENT = REPO_ROOT / "web" / "console" / "src" / "api" / "client.js"
MODERATION = REPO_ROOT / "web" / "console" / "src" / "api" / "moderation.js"
USE_METADATA = REPO_ROOT / "web" / "console" / "src" / "composables" / "useMetadata.js"
ROUTER = REPO_ROOT / "web" / "console" / "src" / "router.js"

NODE_HARNESS = r"""
import { pathToFileURL } from 'node:url'

const client = await import(pathToFileURL(process.argv[1]).href)
const moderation = await import(pathToFileURL(process.argv[2]).href)

const out = {}
async function capture(name, fn) {
  try {
    out[name] = { ok: true, result: await fn() }
  } catch (exc) {
    out[name] = {
      ok: false,
      error: {
        code: exc?.code ?? null,
        message: exc?.message ?? String(exc),
        retryable: exc?.retryable ?? null,
        status: exc?.status ?? null,
      },
    }
  }
}

await capture('html-502', async () => {
  await client.request('/x', {
    fetchImpl: async () => new Response('<html>502 Bad Gateway</html>', { status: 502 }),
  })
})

await capture('html-400', async () => {
  await client.request('/x', {
    fetchImpl: async () => new Response('<html>400 Bad Request</html>', { status: 400 }),
  })
})

await capture('string-error-503', async () => {
  await client.request('/x', {
    fetchImpl: async () =>
      new Response(JSON.stringify({ error: 'upstream timeout' }), {
        status: 503,
        headers: { 'content-type': 'application/json' },
      }),
  })
})

await capture('moderation-url-encoding', async () => {
  const seen = []
  const req = async (path) => {
    seen.push(path)
    return { data: {} }
  }
  await moderation.banWithResolution({
    request: req,
    authToken: 't',
    reportId: 'rep/1?x=1#a',
    accountId: 'acc/2?y=2',
    reason: 'test',
  })
  await moderation.resolveReportOrAlreadyHandled({
    request: req,
    authToken: 't',
    reportId: 'rep/3#z',
    decision: 'dismissed',
    reason: 'test',
  })
  await moderation.liftBanOrAlreadyLifted({
    request: req,
    authToken: 't',
    accountId: 'acc/4?k=v',
    reason: 'test',
  })
  return seen
})

console.log(JSON.stringify(out))
"""


class ConsoleHardeningDA526Test(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        node = shutil.which("node")
        if node is None:
            raise AssertionError("node 不在 PATH 中")
        completed = subprocess.run(
            [node, "--input-type=module", "-e", NODE_HARNESS, str(CLIENT), str(MODERATION)],
            cwd=REPO_ROOT,
            capture_output=True,
            encoding="utf-8",
            errors="replace",
            timeout=120,
        )
        if completed.returncode != 0:
            raise AssertionError(f"node harness 失败:\n{completed.stderr}")
        lines = [line for line in completed.stdout.splitlines() if line.strip()]
        cls.observed = json.loads(lines[-1])

    def test_5xx_non_json_is_retryable_and_carries_status(self) -> None:
        err502 = self.observed["html-502"]["error"]
        self.assertEqual(err502["code"], "CLIENT-INVALID-RESPONSE")
        self.assertEqual(err502["status"], 502)
        self.assertTrue(err502["retryable"])

        err400 = self.observed["html-400"]["error"]
        self.assertEqual(err400["status"], 400)
        self.assertFalse(bool(err400["retryable"]))

    def test_non_object_error_field_does_not_format_undefined_and_preserves_5xx_retryable(self) -> None:
        err = self.observed["string-error-503"]["error"]
        self.assertNotIn("undefined", err["message"])
        self.assertEqual(err["status"], 503)
        self.assertTrue(err["retryable"])

    def test_moderation_paths_encode_uri_components(self) -> None:
        paths = self.observed["moderation-url-encoding"]["result"]
        self.assertEqual(
            paths,
            [
                "/api/admin/v1/moderation/reports/rep%2F1%3Fx%3D1%23a/resolution",
                "/api/admin/v1/moderation/accounts/acc%2F2%3Fy%3D2/ban",
                "/api/admin/v1/moderation/reports/rep%2F3%23z/resolution",
                "/api/admin/v1/moderation/accounts/acc%2F4%3Fk%3Dv/ban",
            ],
        )

    def test_use_metadata_publishes_loading_snapshot_before_await(self) -> None:
        src = USE_METADATA.read_text(encoding="utf-8")
        load_body = src.split("async function load()", 1)[1].split("function dispose()", 1)[0]
        self.assertIn("controller.snapshot", load_body)
        idx_snap = load_body.index("controller.snapshot")
        idx_await = load_body.index("await ")
        self.assertLess(idx_snap, idx_await)

    def test_router_removes_hashchange_listener_on_unmount(self) -> None:
        src = ROUTER.read_text(encoding="utf-8")
        self.assertIn("onUnmounted", src)
        self.assertIn("removeEventListener('hashchange'", src)


if __name__ == "__main__":
    unittest.main()

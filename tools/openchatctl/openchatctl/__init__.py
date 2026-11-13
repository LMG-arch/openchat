"""openchatctl - the single unified CLI for openchat (manual section 6).

Grows task by task; every registered command must be a real, runnable
implementation (no stubs). Exit codes: 0 ok, 1 business failure, 2 usage,
3 auth, 4 contract/check failure, 5 environment, 6 conflict.
"""

__version__ = "0.1.0"

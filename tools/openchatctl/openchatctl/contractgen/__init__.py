"""Self-built contract generator & validators (T-P0-03, manual section 3).

Subcommands wired in openchatctl.__main__:
  contract validate  CK-01: source syntax, 18-item structure, ref integrity,
                     dictionary rules, allowlist structure
  contract generate  produce contracts/generated/ (single pass, read-only, reproducible)
  contract check     CK-02: byte reproduction + manifest hash audit
  contract routes    CK-03: allowlist <-> OpenAPI cross-checks
  contract diff      CK-12: fingerprint vs compat.baseline.json
  contract baseline  write compat.baseline.json (generator-owned)
"""

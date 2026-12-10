"""Phase 2 code mode execution-surface spike.

This package is deliberately outside the production tool surface. It proves
that a QuickJS WASM child process can run a programmatic tool call through a
parent-owned gateway without exposing node, fs, net, process, import, or
console to the guest. It is not wired into Chat/Run and is not MVP-ready.
"""


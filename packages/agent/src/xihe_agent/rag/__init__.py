"""Agent-side RAG surface is embed-only.

CP owns chunking, storage, retrieval and audit. The only Agent module is
``dashscope``, which renders a provider body and sends it to CP dispatch.
"""

__all__: list[str] = []

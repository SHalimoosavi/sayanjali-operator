"""Xiaomi MiMo Chat Completions (OpenAI-compatible), streamed.

MiMo-V2.6-Flash is omni-modal (image/video/audio/text input). It emits hidden
reasoning tokens that count against max_tokens: Freefall's 600-token command
budget is often spent before any command line appears, so raise the cap and
ask for minimal reasoning.
"""

from __future__ import annotations

from typing import Sequence

from .base import Frame, Message
from .openai_compatible import OpenAICompatibleProvider


class MiMoProvider(OpenAICompatibleProvider):
    vendor = "mimo"

    def __init__(self, model: str, api_key: str | None, base_url: str):
        super().__init__(model, api_key, base_url, vendor="mimo")

    def payload(self, messages: list[Message], images: Sequence[Frame], max_tokens: int) -> dict:
        p = super().payload(messages, images, max_tokens)
        # Reasoning tokens count in completion_tokens on MiMo, and can exceed
        # the whole planner budget on a busy screenshot.
        p["max_tokens"] = max(int(max_tokens), 4096)
        # MiMo's own default temperature is 1.0; 0.2 made its hidden
        # reasoning loop until the token cap was gone.
        p["temperature"] = 0.7
        p["top_p"] = 0.95
        p["reasoning"] = {"effort": "minimal"}
        return p


def create(model: str, config) -> MiMoProvider:
    return MiMoProvider(model, config.api_key("mimo"), config.base_url("mimo"))

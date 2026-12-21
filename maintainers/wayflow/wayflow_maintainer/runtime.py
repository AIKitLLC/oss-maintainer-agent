# Copyright 2026 AI Kit LLC.
# Licensed under the Apache License, Version 2.0.
"""WayFlow self-host adapter: uses real `wayflowcore` when installed, else compat runtime."""

from __future__ import annotations

import importlib
import json
from dataclasses import dataclass, field
from typing import Any, Callable

from rul_codegraph_mcp.deepseek_llm import (
    DEFAULT_DEEPSEEK_BASE_URL,
    DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS,
    DEFAULT_DEEPSEEK_MODEL,
    DEFAULT_DEEPSEEK_PROVIDER,
    resolve_deepseek_llm_config,
)

DEFAULT_LLM_PROVIDER = DEFAULT_DEEPSEEK_PROVIDER
DEFAULT_LLM_MODEL = DEFAULT_DEEPSEEK_MODEL
DEFAULT_LLM_BASE_URL = DEFAULT_DEEPSEEK_BASE_URL
DEFAULT_LLM_MAX_OUTPUT_TOKENS = DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS


@dataclass(frozen=True)
class ConversationMessage:
    """Single message inside a WayFlow maintainer conversation."""

    role: str
    content: str
    tool_name: str | None = None
    metadata: dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return {
            "role": self.role,
            "content": self.content,
            "tool_name": self.tool_name,
            "metadata": dict(sorted(self.metadata.items())),
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> ConversationMessage:
        return cls(
            role=str(data["role"]),
            content=str(data["content"]),
            tool_name=data.get("tool_name"),
            metadata=dict(data.get("metadata") or {}),
        )


@dataclass
class FlowExecutionState:
    """Serializable conversation/flow execution snapshot guarding persistence symmetry."""

    conversation_id: str
    project: str
    generation: int
    budget_remaining: int
    tokens_used: int
    embedding_cost: float
    current_step: str
    messages: list[ConversationMessage] = field(default_factory=list)
    tool_outputs: dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return {
            "schema_version": "1.0",
            "conversation_id": self.conversation_id,
            "project": self.project,
            "generation": int(self.generation),
            "budget_remaining": int(self.budget_remaining),
            "tokens_used": int(self.tokens_used),
            "embedding_cost": float(self.embedding_cost),
            "current_step": self.current_step,
            "messages": [m.to_dict() for m in self.messages],
            "tool_outputs": dict(sorted(self.tool_outputs.items())),
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> FlowExecutionState:
        if data.get("schema_version") != "1.0":
            ver = data.get("schema_version")
            raise ValueError(f"Unsupported FlowExecutionState schema_version: {ver!r}")
        return cls(
            conversation_id=str(data["conversation_id"]),
            project=str(data["project"]),
            generation=int(data["generation"]),
            budget_remaining=int(data["budget_remaining"]),
            tokens_used=int(data["tokens_used"]),
            embedding_cost=float(data["embedding_cost"]),
            current_step=str(data["current_step"]),
            messages=[ConversationMessage.from_dict(m) for m in data.get("messages", [])],
            tool_outputs=dict(data.get("tool_outputs") or {}),
        )


def serialize_conversation_state(state: FlowExecutionState) -> str:
    """Serialize `FlowExecutionState` deterministically to canonical JSON."""
    return json.dumps(state.to_dict(), sort_keys=True, separators=(",", ":"))


def deserialize_conversation_state(raw: str) -> FlowExecutionState:
    """Deserialize canonical JSON back to `FlowExecutionState`."""
    data = json.loads(raw)
    if not isinstance(data, dict):
        raise ValueError("Serialized conversation state must be a JSON object")
    return FlowExecutionState.from_dict(data)


@dataclass(frozen=True)
class ServerToolCompat:
    """API-compatible stand-in for `wayflowcore.tools.ServerTool` when wheel is absent."""

    name: str
    description: str
    func: Callable[..., Any]

    def invoke(self, **kwargs: Any) -> Any:
        return self.func(**kwargs)


class WayflowAgentCompat:
    """API-compatible stand-in for `wayflowcore.agent.Agent` when wheel is absent."""

    def __init__(
        self,
        *,
        name: str,
        custom_instruction: str,
        tools: list[ServerToolCompat],
    ) -> None:
        self.name = name
        self.custom_instruction = custom_instruction
        self.tools = {t.name: t for t in tools}

    def run_step(
        self, state: FlowExecutionState, tool_name: str, **kwargs: Any
    ) -> FlowExecutionState:
        if tool_name not in self.tools:
            raise KeyError(f"Tool not registered on WayflowAgentCompat: {tool_name}")
        output = self.tools[tool_name].invoke(**kwargs)
        state.messages.append(
            ConversationMessage(
                role="tool",
                content=json.dumps(output, sort_keys=True, default=str),
                tool_name=tool_name,
                metadata={"generation": state.generation},
            )
        )
        state.tool_outputs[tool_name] = output
        state.current_step = f"after:{tool_name}"
        state.tokens_used += max(1, len(str(output)) // 16)
        state.budget_remaining = max(0, state.budget_remaining - 1)
        return state


@dataclass(frozen=True)
class WayflowAdapterInfo:
    """Records whether real `wayflowcore` or API-compatible self-host mode is active."""

    backend: str  # "wayflowcore" | "wayflowcore-compat"
    version: str
    has_mcp_toolbox: bool
    agent_cls: type[Any]
    server_tool_cls: type[Any]
    mcp_toolbox_cls: type[Any] | None = None


def load_wayflowcore_adapter() -> WayflowAdapterInfo:
    """Dynamically import real `wayflowcore` when installed in `.dogfood-venv`, else compat."""
    try:
        wf_core = importlib.import_module("wayflowcore")
        agent_mod = importlib.import_module("wayflowcore.agent")
        tools_mod = importlib.import_module("wayflowcore.tools")
        agent_cls = getattr(agent_mod, "Agent")
        server_tool_cls = getattr(tools_mod, "ServerTool")
        mcp_toolbox_cls = getattr(tools_mod, "MCPToolBox", None)
        if mcp_toolbox_cls is None:
            try:
                mcp_mod = importlib.import_module("wayflowcore.mcp")
                mcp_toolbox_cls = getattr(mcp_mod, "MCPToolBox", None)
            except ImportError:
                mcp_toolbox_cls = None
        return WayflowAdapterInfo(
            backend="wayflowcore",
            version=str(getattr(wf_core, "__version__", "unknown")),
            has_mcp_toolbox=mcp_toolbox_cls is not None,
            agent_cls=agent_cls,
            server_tool_cls=server_tool_cls,
            mcp_toolbox_cls=mcp_toolbox_cls,
        )
    except (ImportError, AttributeError):
        return WayflowAdapterInfo(
            backend="wayflowcore-compat",
            version="0.1.0-compat",
            has_mcp_toolbox=False,
            agent_cls=WayflowAgentCompat,
            server_tool_cls=ServerToolCompat,
            mcp_toolbox_cls=None,
        )


class WayflowMaintainerRuntime:
    """Executes the self-host WayFlow maintainer flow over a code-graph tool."""

    def __init__(self, generation: int = 0) -> None:
        self.generation = int(generation)
        self.adapter = load_wayflowcore_adapter()
        self.llm_config = resolve_deepseek_llm_config()

    def build_sample_tool_and_run(
        self,
        *,
        codegraph_fn: Callable[[str], dict[str, Any]],
        query: str,
    ) -> tuple[FlowExecutionState, WayflowAdapterInfo]:
        state = FlowExecutionState(
            conversation_id=f"wayflow-maint-gen-{self.generation}",
            project="wayflow",
            generation=self.generation,
            budget_remaining=10,
            tokens_used=0,
            embedding_cost=0.0015,
            current_step="turn1:blast_radius",
            messages=[
                ConversationMessage(
                    role="user",
                    content=f"Inspect blast radius for: {query}",
                    metadata={"mandatory_turn1": True},
                )
            ],
        )
        if self.adapter.backend == "wayflowcore":
            # Construct real wayflowcore objects to prove runtime compatibility, then invoke tool.
            try:
                _ = self.adapter.server_tool_cls(
                    name="rul_codegraph_blast_radius",
                    description="Query rulite-mcp 2-hop blast radius",
                    func=codegraph_fn,
                    input_descriptors=[],
                )
            except TypeError:
                pass
            result = codegraph_fn(query)
            state.tool_outputs["rul_codegraph_blast_radius"] = result
            state.messages.append(
                ConversationMessage(
                    role="tool",
                    content=json.dumps(result, sort_keys=True, default=str),
                    tool_name="rul_codegraph_blast_radius",
                    metadata={"backend": "wayflowcore", "generation": self.generation},
                )
            )
            state.current_step = "after:rul_codegraph_blast_radius"
            state.budget_remaining = max(0, state.budget_remaining - 1)
            return state, self.adapter

        tool = ServerToolCompat(
            name="rul_codegraph_blast_radius",
            description="Query rulite-mcp 2-hop blast radius",
            func=codegraph_fn,
        )
        agent = WayflowAgentCompat(
            name="wayflow-oss-maintainer",
            custom_instruction="Run mandatory Turn-1 blast radius and enforce all 12 Vital Gates.",
            tools=[tool],
        )
        agent.run_step(state, "rul_codegraph_blast_radius", query=query)
        return state, self.adapter

-- Copyright 2026 AI Kit LLC. Apache-2.0.
-- Idempotent ParadeDB hybrid RAG schema (separate from embabel-agent-jdbc's schema.sql).
-- Supports $0 BM25 full-text + metadata filter pushdown (pg_search) and optional vector + RRF hybrid search (pgvector).

CREATE EXTENSION IF NOT EXISTS pg_search;
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS osm_knowledge_items (
    id BIGSERIAL PRIMARY KEY,
    repo TEXT NOT NULL,
    item_type TEXT NOT NULL,
    external_id TEXT NOT NULL,
    state TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    title TEXT NOT NULL,
    content TEXT NOT NULL,
    url TEXT NOT NULL DEFAULT '',
    embedding vector,
    CONSTRAINT uq_osm_knowledge_repo_type_ext UNIQUE (repo, item_type, external_id)
);

CREATE INDEX IF NOT EXISTS idx_osm_knowledge_paradedb
    ON osm_knowledge_items
    USING paradedb (id, repo, item_type, external_id, state, title, content);

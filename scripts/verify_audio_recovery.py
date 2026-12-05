#!/usr/bin/env python3
"""Source-level regression checks for SonicMix native output recovery invariants."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def read(path: str) -> str:
    return (ROOT / path).read_text(encoding="utf-8")


def function_body(source: str, signature: str) -> str:
    start = source.index(signature)
    opening = source.index("{", start)
    depth = 0
    for index in range(opening, len(source)):
        if source[index] == "{":
            depth += 1
        elif source[index] == "}":
            depth -= 1
            if depth == 0:
                return source[opening + 1:index]
    raise AssertionError(f"Unclosed function: {signature}")


header = read("app/src/main/cpp/AudioEngine.h")
engine = read("app/src/main/cpp/AudioEngine.cpp")
bridge = read("app/src/main/cpp/AudioBridge.cpp")

# The real-time callback remains free of JNI, logging, locks and heap allocation.
callback = function_body(engine, "oboe::DataCallbackResult AudioEngine::onAudioReady")
for forbidden in ("JNIEnv", "CallVoidMethod", "SM_LOG", "__android_log_print",
                  "lock_guard", "unique_lock", "new ", "malloc(", "std::vector"):
    assert forbidden not in callback, f"Real-time callback contains forbidden operation: {forbidden}"

# Preserve the single-producer/single-consumer and generation-based clear handshake.
assert "sole producer" in header and "sole" in header and "consumer" in header
assert "clearGeneration_" in header and "clearAck_" in header
assert "clearGeneration_.load" in function_body(engine, "bool RingBuffer::write")
assert "clearAck_.store" in function_body(engine, "void RingBuffer::serviceClear")

# Failed starts/restarts retain the expected-running intent and schedule recovery.
for signature in ("bool AudioEngine::start()", "bool AudioEngine::restart()"):
    body = function_body(engine, signature)
    assert "engineEnabled_.store(true" in body
    assert "requestRecovery()" in body
    assert "engineEnabled_.store(false" not in body

# Stale closed/disconnected streams are not accepted as healthy streams.
open_body = function_body(engine, "bool AudioEngine::openStreamLocked()")
assert "StreamState::Starting" in open_body and "StreamState::Started" in open_body
assert "stream_->close()" in open_body

# Recovery retries indefinitely with capped exponential backoff and reports failure.
recovery = function_body(engine, "void AudioEngine::recoveryLoop()")
assert "kInitialBackoffMs = 200" in recovery
assert "kMaximumBackoffMs = 2000" in recovery
assert "backoffMs = std::min(backoffMs * 2, kMaximumBackoffMs)" in recovery
assert "kUnavailableFailureThreshold = 5" in recovery
assert "kRecoveryStateUnavailable" in recovery
assert "while (!shuttingDown_" in recovery
assert "recoveryStateCallback_" in header
assert "notifyRecoveryState" in engine

# JNI callback registration must remain on the control/recovery path, never onAudioReady.
assert "nativeGetStreamState" in bridge
print("Audio output recovery source invariants: PASS")

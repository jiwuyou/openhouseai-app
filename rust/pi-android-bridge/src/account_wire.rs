//! Normalize only the account Messages wire projection; Pi's transcript stays unchanged.
use serde_json::{Value, json};
use std::collections::HashSet;

#[derive(Debug, PartialEq, Eq)]
pub(super) enum HistoryError {
    InvalidMessage,
    InvalidToolId,
    DuplicateToolCall,
    UnmatchedResult,
    MissingResults,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Role {
    User,
    Assistant,
}

struct Turn {
    role: Role,
    blocks: Vec<Value>,
}

pub(super) fn normalize_messages(messages: &mut Value) -> Result<(), HistoryError> {
    let raw = messages
        .as_array_mut()
        .ok_or(HistoryError::InvalidMessage)?;
    let mut turns: Vec<Turn> = Vec::with_capacity(raw.len());
    for mut message in std::mem::take(raw) {
        let role = match message["role"].as_str() {
            Some("user") => Role::User,
            Some("assistant") => Role::Assistant,
            _ => return Err(HistoryError::InvalidMessage),
        };
        let mut blocks = match message["content"].take() {
            Value::Array(blocks) => blocks,
            _ => return Err(HistoryError::InvalidMessage),
        };
        // Images and provider-signed thinking do not leave Android on the account route.
        blocks.retain(|block| block["type"] != "thinking" && block["type"] != "redacted_thinking");
        for block in &mut blocks {
            if block["type"] == "image" {
                *block =
                    json!({"type":"text","text":"[Image omitted: account model is text-only]"});
            } else if block["type"] == "tool_result" {
                if let Some(items) = block["content"].as_array_mut() {
                    for item in items {
                        if item["type"] == "image" {
                            *item = json!({"type":"text","text":"[Tool image omitted]"});
                        }
                    }
                }
            }
        }
        if blocks.is_empty() {
            continue;
        }
        // Pi emits each tool result as its own user message. The Messages wire format
        // expects one contiguous user turn immediately after the assistant's calls.
        if let Some(previous) = turns.last_mut().filter(|turn| turn.role == role) {
            if role == Role::Assistant && previous.blocks.iter().any(is_tool_call) {
                // A second assistant cannot satisfy the previous turn's outstanding calls.
                return Err(HistoryError::MissingResults);
            }
            previous.blocks.append(&mut blocks);
        } else {
            turns.push(Turn { role, blocks });
        }
    }

    let mut pending = HashSet::new();
    for turn in &mut turns {
        match turn.role {
            Role::Assistant => {
                if !pending.is_empty() {
                    return Err(HistoryError::MissingResults);
                }
                for call in turn.blocks.iter().filter(|block| is_tool_call(block)) {
                    let id = tool_id(&call["id"])?;
                    if !pending.insert(id.to_owned()) {
                        return Err(HistoryError::DuplicateToolCall);
                    }
                }
            }
            Role::User => {
                let (mut results, mut text): (Vec<_>, Vec<_>) = std::mem::take(&mut turn.blocks)
                    .into_iter()
                    .partition(|block| block["type"] == "tool_result");
                for result in &results {
                    if !pending.remove(tool_id(&result["tool_use_id"])?) {
                        return Err(HistoryError::UnmatchedResult);
                    }
                }
                if !pending.is_empty() {
                    return Err(HistoryError::MissingResults);
                }
                // Stable within each group: all tool results precede ordinary user text.
                results.append(&mut text);
                turn.blocks = results;
            }
        }
    }
    if !pending.is_empty() {
        return Err(HistoryError::MissingResults);
    }
    *raw = turns
        .into_iter()
        .map(|turn| {
            json!({
                "role": match turn.role { Role::User => "user", Role::Assistant => "assistant" },
                "content": turn.blocks,
            })
        })
        .collect();
    Ok(())
}

fn is_tool_call(value: &Value) -> bool {
    value["type"] == "tool_use"
}

fn tool_id(value: &Value) -> Result<&str, HistoryError> {
    value
        .as_str()
        .filter(|id| !id.trim().is_empty())
        .ok_or(HistoryError::InvalidToolId)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn calls(ids: &[&str]) -> Value {
        json!({"role":"assistant","content":ids.iter().map(|id| json!({"type":"tool_use","id":id})).collect::<Vec<_>>()})
    }
    fn outcome(id: &str) -> Value {
        json!({"role":"user","content":[{"type":"tool_result","tool_use_id":id,"content":[]} ]})
    }
    fn user() -> Value {
        json!({"role":"user","content":[{"type":"text","text":"next"}]})
    }

    #[test]
    fn unresolved_or_cancelled_history_cannot_create_a_fake_result_or_cross_a_turn() {
        for mut case in [
            json!([calls(&["first", "missing"]), outcome("first")]),
            json!([calls(&["first", "missing"]), outcome("first"), user()]),
            json!([calls(&["missing"]), calls(&["later"]), outcome("later")]),
            json!([
                calls(&["missing"]),
                user(),
                calls(&["later"]),
                outcome("missing"),
                outcome("later")
            ]),
        ] {
            assert_eq!(
                normalize_messages(&mut case),
                Err(HistoryError::MissingResults)
            );
        }
    }

    #[test]
    fn duplicate_and_orphan_ids_are_rejected() {
        let mut duplicate_call = json!([calls(&["id", "id"]), outcome("id")]);
        assert_eq!(
            normalize_messages(&mut duplicate_call),
            Err(HistoryError::DuplicateToolCall)
        );
        for mut case in [
            json!([outcome("orphan")]),
            json!([calls(&["id"]), outcome("id"), outcome("id")]),
        ] {
            assert_eq!(
                normalize_messages(&mut case),
                Err(HistoryError::UnmatchedResult)
            );
        }
    }

    #[test]
    fn call_ids_are_matched_within_their_own_assistant_turn() {
        let mut wire = json!([
            calls(&["reused"]),
            outcome("reused"),
            calls(&["reused"]),
            outcome("reused"),
            user()
        ]);
        normalize_messages(&mut wire).unwrap();
        assert_eq!(
            wire,
            json!([calls(&["reused"]), outcome("reused"), calls(&["reused"]),
            {"role":"user","content":[outcome("reused")["content"][0], user()["content"][0]]}])
        );
    }
}

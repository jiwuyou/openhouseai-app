# DeepSeek account protocol attribution

Rescue's independent account transport directly reuses `deepseek-rust-chat` 0.1.0 `src/upstream.rs` (local owner-provided snapshot, SHA-256 `79a7229175300758a113554a1670fed587aa0f914d1968788178ba2c5d12f9a0`). The project owner authorized this reuse in OpenHouse/Rescue on 2026-12-01 for the local integration; no third-party distribution permission is inferred. OpenHouse uses its own client identity. Axum and the source project's web UI, cookies and session storage are not included. Android's existing callback and Keystore orchestration are retained, and the independent flow does not load or run Harness.

The source project and Rescue's previous transport referenced DeepSeek Harness's `packages/credentials/deepseek-account` and `packages/llm/llm-deepseek-account` implementations. The existing DeepSeek MIT notice is preserved below; it does not grant a license to the owner's separate source project. This uses an internal DeepSeek Platform protocol, not a public, stable third-party API. It may stop working if DeepSeek changes that protocol. Third-party Cargo dependencies retain their own licenses.

Review reference: DeepSeek Harness commit `39163dd30f703a79079e2d2446545cff3c453738`. Release baseline `dsh-v0.2.2-rc.3` resolves to `38a6a5c965aa99ab525161efb7cc5cf1fe62fced`; these are not identical source revisions. The reviewed account service adds callback Host/origin validation relative to that release. Android implements its own loopback listener with Host, callback path and state validation. This records the confirmed review reference, not an independently verified original port commit.

MIT License

Copyright (c) 2026 DeepSeek

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

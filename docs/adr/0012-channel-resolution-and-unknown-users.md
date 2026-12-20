# 0012. Channel resolution and unknown users

- Status: Accepted
- Date: 2026-11-02
- Register entries: D-056, D-057
- Document status: Approved, last checked against the code on 2026-11-02

## Context

One request can reach a user on several channels. Which channels depends on three things: what the host asked for, what the notification type supports, and what the user has enabled. A request can also name a user the host's `UserPreferenceResolver` does not know.

## Decision

- **Channel resolution:**
  - If the host gave `preferredChannels`, start from those. Otherwise, start from the type's supported channels in `NotificationTypeRegistry`.
  - Keep only the channels the user has enabled.
  - If nothing is left, nothing is queued, and the request row is kept, marked failed with the reason `NO_CHANNEL`.
  - Explicit channels take precedence over the registry (for example, SMS for `ORDER_CONFIRMATION` when the host asks for it).
- **Unknown user:** if `UserPreferenceResolver.resolve()` returns `null`, nothing is queued, and the request row is kept, marked failed with the reason `UNKNOWN_USER`.
- This happens in the expand step (ADR 0010).

## Consequences

- A user never receives a notification on a channel they have not enabled.
- A host can deliberately send on a channel the type does not list. Explicit channels are not checked against the type's supported channels at all, so an OTP can go out by EMAIL if the host asks for it. This is intended (register D-153).
- The host has already got a `CREATED` response by then, so the kept request row is the only record of why nothing was sent (register D-143).

## Alternatives rejected

The register records no rejected alternatives for these decisions.

## In the code

- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/expansion/RequestExpander.java` (`expand`, `channelsFor`)
- `beacon-core/src/main/java/io/github/abdulmalikalayande/beacon/core/defaults/DefaultNotificationTypeRegistry.java`
- Tests in `RequestExpanderTest`: `missingChannelsAndPriority_comeFromTheType`, `readyRequest_isExpandedPerChannel`, `noChannelOverlap_requestIsKeptAsFailed`, `userWithoutChannels_requestIsKeptAsFailed`, `unknownUser_requestIsKeptAsFailed`.
- A `null` set of enabled channels is treated as none enabled (register G-22).

//! Parts of a stand-in for a TailRemote host, for tests that have to give the same answer every time.
//!
//! - `net`: a UDP socket that delays and loses packets on request, so a slow network needs no root rights
//! - `session`: the answering side of one WebRTC session, with the `input` and `mouse` channels of TailRemote v2.4.0
//! - `input`: what arrived on those channels, with the time of arrival

pub mod input;
pub mod net;
pub mod session;
pub mod tone;

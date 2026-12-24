# Security

**Do not describe a security problem in a public issue.**

- On GitLab: open an issue and tick *This issue is confidential* before you save it.
- On GitHub: *Security* → *Report a vulnerability*. If that button is missing, open an issue that says only that you want to report a security problem, without details.

Please write which version it is, what somebody could do with it, and how to see it. Leave out real tokens and addresses. This is a spare-time project: there is no promised time for an answer and no reward.

**Supported version:** only the newest release gets fixes.

**Known, and not a fault of the app**

- With an `http` address, the token and the exchange that sets up the connection are not encrypted. That is how TailRemote's direct mode works. The Android app therefore accepts `http` only for private and Tailscale IPv4 addresses.
- Whoever has the token and reaches the computer can control it. A computer that you remove from the list is also removed from the encrypted storage, but the token stays valid until you change it in TailRemote.

Problems of the program on the computer belong to [TailRemote](https://github.com/LewisOrton/tailremote).

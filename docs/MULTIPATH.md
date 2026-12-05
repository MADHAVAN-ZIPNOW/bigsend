# Multipath: what it can and cannot do

**Built:** racing paths at connect time (`PathRacer`): direct IPv6, direct IPv4, relay are tried together, the first that works is used, and a transfer can **resume on a different path** after a drop (tested: path 1 dies after about half the file, path 2 sends only the missing chunks).

**Not built: using two paths at the same time for one file** (for example Wi-Fi plus mobile data added together). Reasons:

1. The security design uses **one encrypted channel per session**. Splitting a transfer over two connections means two channels, two nonce spaces and a scheduler that re-orders chunks. That is a new design and a new security review, not an add-on.
2. On Android the app can bind a socket to Wi-Fi or to mobile data, but on many phones mobile data is switched off or throttled while Wi-Fi is connected, and a carrier may charge for it. Silent use of mobile data would break the "never surprise the user with data costs" rule.
3. Between two phones on the same Wi-Fi the Wi-Fi is already the bottleneck, so a second path adds nothing.

Where it could help later: a phone on a slow Wi-Fi uploading to temporary storage while mobile data is allowed by the user. That is a store-and-forward upload with several parallel part uploads, which is already how parts work (parts are independent). Parallel part uploads are a small change; they are listed in the Phase 10 backlog, not built.

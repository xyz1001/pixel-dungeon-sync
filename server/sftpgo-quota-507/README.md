# Built-in WebDAV: HTTP 507 on storage quota exhaustion

The built-in service uses SFTPGo v2.7.6. Its pinned WebDAV library converts
mid-upload write failures, including storage quota exhaustion, into a generic
HTTP 405. The Android client cannot reliably infer the cause from that status.

These patches target the exact upstream SFTPGo and WebDAV revisions pinned in
`build.sh`. The WebDAV library allows its caller to identify an insufficient
storage error on PUT. SFTPGo opts in only for a confirmed storage quota
rejection, including an exhausted storage quota at open and a storage byte
limit reached while streaming. Transfer quotas, independent maximum file-size
restrictions, and quota lookup failures aren't treated as storage exhaustion.
This does not detect physical disk failures, change allocation, return free-space
properties, or add any deletion or retry behavior. No nginx rewrite is needed.

## Local verification and build

Use a disposable Linux environment with Go 1.26 or newer, Git, Python 3, a C
compiler and libcrypt development headers, and access to the pinned upstream
sources and Go modules. The integration test runs real SFTPGo test listeners on
fixed loopback ports; don't run it on a production host.

```sh
bash server/sftpgo-quota-507/build.sh test
bash server/sftpgo-quota-507/build.sh build /absolute/path/to/new/sftpgo
```

The script uses temporary source and test directories and does not install the
binary, read production configuration, or restart services. The build uses the
host architecture and enables `unixcrypt` to match the deployed image's feature
set.

## Deployment checks

Review this as a replacement SFTPGo binary for the existing container, not as a
replacement for the running service configuration. Build for the container's
Linux architecture and verify the binary works in the intended base image.
Keep the existing configuration, volumes, private management listener, nginx
authorization gate, separate upload routes, and quotas unchanged. Keep the
original image available for rollback. In a staging deployment, verify a normal
upload returns 201, an upload blocked by a storage quota returns 507 through
nginx, and the rejection leaves no partial backup. Test with disposable data
before any production rollout.

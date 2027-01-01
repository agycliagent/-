// Android integration for cloudflared, Apache-2.0.
// Added for this APK. Use the platform resolver for raw DNS questions.
package main

/*
#cgo LDFLAGS: -landroid
#include <android/multinetwork.h>
*/
import "C"

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"time"

	"golang.org/x/sys/unix"
)

// The cgo resolver uses bionic getaddrinfo for A/AAAA. Go always resolves
// SRV/TXT itself on Unix, even with cgo. Keep the existing resolver object:
// Cloudflare's edge discovery captures its method values during package init.
func init() {
	net.DefaultResolver.Dial = func(ctx context.Context, _, _ string) (net.Conn, error) {
		local, remote := net.Pipe()
		go serveSystemDNS(ctx, remote)
		return local, nil
	}
}

// net.Resolver uses length-prefixed DNS messages on stream connections.
// The pipe is in-process. No DNS proxy or network listener is created.
func serveSystemDNS(ctx context.Context, stream net.Conn) {
	defer stream.Close()
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	deadline, _ := ctx.Deadline()
	_ = stream.SetDeadline(deadline)
	var size [2]byte
	if _, err := io.ReadFull(stream, size[:]); err != nil {
		return
	}
	n := int(binary.BigEndian.Uint16(size[:]))
	if n < 12 {
		return
	}
	query := make([]byte, n)
	if _, err := io.ReadFull(stream, query); err != nil {
		return
	}
	fd := C.android_res_nsend(C.NETWORK_UNSPECIFIED, (*C.uint8_t)(&query[0]), C.size_t(n), 0)
	if fd < 0 {
		return
	}
	poll := []unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN}}
	for ctx.Err() == nil {
		ready, err := unix.Poll(poll, 100)
		if err == unix.EINTR {
			continue
		}
		if err != nil {
			break
		}
		if ready == 0 {
			continue
		}
		buf := make([]byte, 2+65535)
		var rcode C.int
		// android_res_nresult owns and closes the descriptor, even on failure.
		count := int(C.android_res_nresult(fd, &rcode, (*C.uint8_t)(&buf[2]), C.size_t(len(buf)-2)))
		if count >= 12 && count <= len(buf)-2 {
			binary.BigEndian.PutUint16(buf[:2], uint16(count))
			_, _ = stream.Write(buf[:2+count])
		}
		return
	}
	C.android_res_cancel(fd)
}

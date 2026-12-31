package core

import (
	"context"
	"io"
	"net"
	"sync"
	"sync/atomic"
)

var defaultPool = sync.Pool{
	New: func() any {
		buf := make([]byte, DefaultBufferSize)
		return &buf
	},
}

func Relay(ctx context.Context, client, upstream net.Conn) error {
	return relayConn(ctx, client, upstream, nil, nil, 0)
}

func relayConn(ctx context.Context, client, upstream net.Conn, stats *Stats, pool *sync.Pool, bufferSize int) error {
	if client == nil || upstream == nil {
		return ErrInvalidAddress
	}
	if ctx == nil {
		ctx = context.Background()
	}
	var upCounter *atomic.Int64
	var downCounter *atomic.Int64
	if stats != nil {
		upCounter = &stats.tcpBytesUp
		downCounter = &stats.tcpBytesDown
	}
	errCh := make(chan error, 2)
	go func() {
		errCh <- copyAndHalfClose(upstream, client, upCounter, pool, bufferSize)
	}()
	go func() {
		errCh <- copyAndHalfClose(client, upstream, downCounter, pool, bufferSize)
	}()
	done := ctx.Done()
	var firstErr error
	completed := 0
	for completed < 2 {
		select {
		case <-done:
			_ = client.Close()
			_ = upstream.Close()
			done = nil
		case err := <-errCh:
			completed++
			if err != nil {
				if firstErr == nil {
					firstErr = err
				}
				_ = client.Close()
				_ = upstream.Close()
			}
		}
	}
	_ = client.Close()
	_ = upstream.Close()
	if ctx.Err() != nil {
		return ctx.Err()
	}
	return firstErr
}

func copyAndHalfClose(dst, src net.Conn, counter *atomic.Int64, pool *sync.Pool, bufferSize int) error {
	err := copyCounted(dst, src, counter, pool, bufferSize)
	if closer, ok := dst.(interface{ CloseWrite() error }); ok {
		_ = closer.CloseWrite()
	}
	return err
}

func copyCounted(dst io.Writer, src io.Reader, counter *atomic.Int64, pool *sync.Pool, bufferSize int) error {
	var bufPtr *[]byte
	var buf []byte
	if pool != nil {
		v := pool.Get()
		if p, ok := v.(*[]byte); ok && p != nil {
			bufPtr = p
			buf = *p
			if cap(buf) < bufferSize {
				buf = make([]byte, bufferSize)
				*bufPtr = buf
			} else {
				buf = buf[:bufferSize]
			}
			defer func() {
				*bufPtr = buf
				pool.Put(bufPtr)
			}()
		}
	}
	if buf == nil {
		v := defaultPool.Get()
		bufPtr, _ = v.(*[]byte)
		if bufPtr == nil {
			buf = make([]byte, DefaultBufferSize)
			bufPtr = &buf
		} else {
			buf = *bufPtr
		}
		defer func() {
			*bufPtr = buf
			defaultPool.Put(bufPtr)
		}()
	}
	for {
		nr, readErr := src.Read(buf)
		if nr > 0 {
			nw, writeErr := writeAll(dst, buf[:nr])
			if counter != nil && nw > 0 {
				counter.Add(int64(nw))
			}
			if writeErr != nil {
				return writeErr
			}
			if nw != nr {
				return io.ErrShortWrite
			}
		}
		if readErr != nil {
			if readErr == io.EOF {
				return nil
			}
			return readErr
		}
	}
}

func writeAll(w io.Writer, data []byte) (int, error) {
	written := 0
	for written < len(data) {
		n, err := w.Write(data[written:])
		written += n
		if err != nil {
			return written, err
		}
		if n == 0 {
			return written, io.ErrShortWrite
		}
	}
	return written, nil
}

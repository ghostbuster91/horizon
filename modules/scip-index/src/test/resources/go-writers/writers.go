// Package writers is a fixture for scip-go's external symbols: types of other
// packages, here the standard library's, that implement this package's interface.
package writers

import "bytes"

// Writer is what the standard library's buffers already are.
type Writer interface {
	Write(p []byte) (n int, err error)
}

// Count is a Writer of this package's own.
type Count struct{ N int }

// Write counts the bytes it is given.
func (c *Count) Write(p []byte) (int, error) {
	c.N += len(p)
	return len(p), nil
}

// Buffered writes through the interface into a bytes.Buffer.
func Buffered(s string) string {
	var b bytes.Buffer
	var w Writer = &b
	_, _ = w.Write([]byte(s))
	return b.String()
}

// Package unicode is a fixture for the columns scip-go writes: bytes of UTF-8.
package unicode

// Zażółć returns a greeting.
func Zażółć() string { return "gęślą jaźń " + Tail() }

// Tail ends the greeting, after a character outside the BMP.
func Tail() string { s := "🙂"; return s + Zażółć() }

// Ünïcödé has a field and a method with non-ASCII names.
type Ünïcödé struct{ Naïve int }

// Größe reads the field.
func (u Ünïcödé) Größe() int { return u.Naïve + len(Zażółć()) }

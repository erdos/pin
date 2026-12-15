# pin

Nonintrusively hoists non-capturing Clojure forms into reusable, cached constants.

## Installation

Add the library as a git dependency to `deps.edn`:

```clojure
{:deps {io.github.erdos/pin {:git/url "https://github.com/erdos/pin"
                             :git/sha "<latest commit sha>"}}}
```

Require the `dev.erdos.pin` namespace before any code that uses `#pin` or `#pin-lazy`.

## Motivation

Code often contains small expressions that depend on no parameters and get evaluated repeatedly, such as a function composition, formatters, helper functions, etc. Every evaluation allocates, and however small, the cost adds up in tight loops. The usual remedy is to extract these expressions into top-level vars. That means finding a place for each one and giving it a good name, even if it is used in only a single place.

Instead, mark the expression with `#pin`. The compiler hoists the value into a constant, evaluates it once and reuses it on later evaluations:

```clojure
=> (defn f [] (fn [x] (inc x)))
=> (identical? (f) (f)) ; => false
=> (defn f' [] #pin (fn [x] (inc x)))
=> (identical? (f') (f')) ; => true
```

Note that relying heavily on `#pin` can encourage long functions with too many responsibilities.
Extracting and naming a complex subexpression is often the better design. Also, pin only immutable, thread-safe values.

### Example use cases

`#pin` pays off for any expression that does work each time it is evaluated: a function call, a constructor, a var dereference or a fn literal. A literal collection made only of constants needs no `#pin`, because the compiler already hoists it.

Cache a constant response map in a Ring handler. `#pin` fits well when a function contains many small expressions that are each used in only one place:

```clojure
(defn wrap-auth [handler secret]
  (fn [req]
    (if (valid? req secret)
      (handler req)
      #pin {:status  401
            :headers {"content-type" "text/plain"}
            :body    (render-error "Unauthorized")})))
```

Function values built from other functions no longer allocate a new closure on every call:

```clojure
(->> lines
     (map #pin (comp str/trim str/lower-case))
     (remove #pin (complement seq)))
(update counts word #pin (fnil inc 0))
```

A transducer is stateless and is often better to keep where it is used rather than extracting:

```clojure
(into []
      #pin (comp (take-nth 2)
                 (map inc)
                 (filter odd?)
                 (take 2))
      xs)
```

## How it works

At macroexpansion time, `#pin` compiles the form into a class of its own. The compiler stores the expansion as a constant of the enclosing class, so the form is evaluated exactly once, when that class is loaded, and each use is a static field read. This works the same way from source and from AOT-compiled code.

The form may use any var that is already defined, but not local variables: a local would make the shared value depend on a particular call, so it is a compile-time error. `*read-eval*` must be true when the enclosing class is loaded.

## Lazy initialization

To evaluate the value lazily on first use, use the `#pin-lazy` reader macro. It is a combination of `deref`, `#pin` and `delay`.

## Development

`./run test` runs the tests, `./run aot` runs them from AOT-compiled classes and `./run repl` starts a REPL.

## License

Copyright (c) Janos Erdos. All rights reserved. The use and distribution terms for this software are covered by the Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/) which can be found in the file LICENSE.txt at the root of this distribution. By using this software in any fashion, you are agreeing to be bound by the terms of this license. You must not remove this notice, or any other, from this software.

(ns dev.erdos.pin-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.spec.alpha :as s]
            [dev.erdos.pin :refer [pin]]))

(defn- pin-error
  "Eval `form`; return the root exception thrown while compiling it, or nil if
  it compiled."
  [form]
  (try (eval form) nil
       (catch Throwable e
         (loop [e e] (if-let [c (ex-cause e)] (recur c) e)))))

(defn- captured-locals
  "Set of locals reported by pin's compile error for `form`, or nil."
  [form]
  (some-> (pin-error form) ex-data :locals set))

(defn- captures?
  "Does (pin body) inside (fn [locals...] ...) fail on a captured local?"
  [locals body]
  (boolean (captured-locals `(fn ~locals (pin ~body)))))

(defn plain [] (fn [x] (inc x)))
(defn pinned [] (pin (fn [x] (inc x))))

(defmacro ^:private compiled-aot?
  "True when this ns is being AOT-compiled; baked into the class as a literal."
  [] *compile-files*)

(def ^:private aot? (compiled-aot?))

(deftest aot-compiled
  (when aot?
    (testing "pinned fn is an AOT-compiled class, not compiled at runtime"
      (is (not (instance? clojure.lang.DynamicClassLoader
                          (.getClassLoader (class (pinned)))))))))

(deftest non-capturing-shared
  (is (not (identical? (plain) (plain))) "control: plain fn allocates")
  (is (identical? (pinned) (pinned)))
  (is (= 2 ((pinned) 1))))

(deftest distinct-sites-distinct-instances
  (is (not (identical? (pin (fn [x] x)) (pin (fn [x] x))))))

(deftest repeated-evaluation-in-loop
  (is (= 1 (count (set (repeatedly 100 pinned))))))

(deftest capture-is-compile-error
  (testing "error is ex-info with a message and the captured locals"
    (let [e (pin-error '(fn [y] (dev.erdos.pin/pin (fn [x] (+ x y)))))]
      (is (instance? clojure.lang.ExceptionInfo e))
      (is (re-find #"must not reference locals" (ex-message e)))
      (is (= #{'y} (set (:locals (ex-data e)))))))
  (testing "multiple locals"
    (is (= '#{a b} (captured-locals '(fn [b a] (dev.erdos.pin/pin (fn [] [a b])))))))
  (testing "capture via let"
    (is (captures? '[y] '(let [z y] (fn [] z)))))
  (testing "capture in nested fn"
    (is (captures? '[y] '(fn [x] (map (fn [e] (+ e y)) [x])))))
  (testing "capture in destructuring default"
    (is (captures? '[d] '(fn [{:keys [a] :or {a d}}] a))))
  (testing "non-fn forms"
    (is (captures? '[y] '(partial + y)))
    (is (captures? '[y] '(Object. y)))
    (is (captures? '[y] '(.foo y)))
    (is (captures? '[y] '(.foo (bar) y)))))

(deftest let-bound-local-capture
  (is (= '#{z} (captured-locals '(let [z 1] (dev.erdos.pin/pin (fn [] z)))))))

(deftest shadowing-is-not-capture
  (testing "param shadows local"
    (let [mk (fn [x] (pin (fn [x] (inc x))))]
      (is (identical? (mk 1) (mk 2)))
      (is (= 11 ((mk 1) 10)))))
  (testing "let shadows local"
    (let [mk (fn [x] (pin (fn [] (let [x 5] x))))]
      (is (identical? (mk 1) (mk 2)))
      (is (= 5 ((mk 1))))))
  (testing "catch shadows local"
    (let [mk (fn [x e] (pin (fn [] (try (throw (Exception. "boom"))
                                         (catch Exception e (.getMessage e))))))]
      (is (identical? (mk 1 2) (mk 3 4)))
      (is (= "boom" ((mk 1 2))))))
  (testing "loop shadows local"
    (let [mk (fn [i] (pin (fn [] (loop [i 0] (if (< i 3) (recur (inc i)) i)))))]
      (is (identical? (mk 1) (mk 2)))
      (is (= 3 ((mk 1))))))
  (testing "let inside non-fn form"
    (let [mk (fn [y] (pin (let [y 2] (* y 10))))]
      (is (identical? (mk 1) (mk 2)))
      (is (= 20 (mk 1))))))

(deftest quoted-symbol-is-not-capture
  (let [mk (fn [y] (pin (fn [] 'y)))]
    (is (identical? (mk 1) (mk 2)))
    (is (= 'y ((mk 1))))))

(deftest anonymous-fn-literal
  (let [mk (fn [] (pin #(inc %)))]
    (is (identical? (mk) (mk)))
    (is (= 2 ((mk) 1)))))

(deftest multi-arity-and-named
  (let [mk (fn [] (pin (fn self
                          ([] (self 3))
                          ([n] (if (pos? n) (self (dec n)) :done)))))]
    (is (identical? (mk) (mk)))
    (is (= :done ((mk))))))

(deftest uses-global-vars-and-java
  (let [mk (fn [] (pin (fn [s] (str (.toUpperCase ^String s) (count s)))))]
    (is (identical? (mk) (mk)))
    (is (= "AB2" ((mk) "ab")))))

(deftest concurrent-first-use-single-instance
  (let [mk   (fn [] (pin (fn [] :x)))
        gate (java.util.concurrent.CountDownLatch. 1)
        futs (doall (repeatedly 16 #(future (.await gate) (mk))))]
    (.countDown gate)
    (is (= 1 (count (distinct (map #(System/identityHashCode @%) futs)))))))

(defn plain-partial [] (partial + 1))
(defn pinned-partial [] (pin (partial + 1)))
(defn pinned-constantly [] (pin (constantly :x)))
(defn pinned-comp [] (pin (comp inc inc)))

(deftest non-fn-forms
  (is (not (identical? (plain-partial) (plain-partial))) "control")
  (is (identical? (pinned-partial) (pinned-partial)))
  (is (= 3 ((pinned-partial) 2)))
  (is (identical? (pinned-constantly) (pinned-constantly)))
  (is (= :x ((pinned-constantly) 1 2)))
  (is (identical? (pinned-comp) (pinned-comp)))
  (is (= 3 ((pinned-comp) 1))))

(def lazy-counter (atom 0))

(deftest evaluated-once
  (let [mk (fn [] (pin (do (swap! lazy-counter inc) (java.util.regex.Pattern/compile "a+"))))]
    (is (identical? (mk) (mk)))
    (is (= 1 @lazy-counter))
    (is (re-matches (mk) "aaa"))))

(deftest pin-reify
  (let [mk (fn [] (pin (reify java.util.function.Supplier (get [_] :v))))]
    (is (identical? (mk) (mk)))
    (is (= :v (.get ^java.util.function.Supplier (mk)))))
  (is (captures? '[y] '(reify java.util.function.Supplier (get [_] y)))))

(defn- pinned-const
  "The Pinned constant inside the expansion of `form`."
  [form]
  (let [[_ [_ c]] (macroexpand-1 form)] c))

(deftest expansion-shape
  (testing "fn form: compiled directly, no thunk"
    (let [e   (pinned-const '(dev.erdos.pin/pin (fn [x] x)))
          txt (binding [*print-dup* true] (pr-str e))
          v   (read-string txt)]
      (is (instance? dev.erdos.pin.Pinned e))
      (is (re-matches #"#=\([^ ()]+\.\)" txt))
      (is (fn? v))
      (is (= 1 (v 1)))))
  (testing "other forms: thunk"
    (let [txt (binding [*print-dup* true]
                (pr-str (pinned-const '(dev.erdos.pin/pin (str "a" 1)))))]
      (is (re-matches #"#=\(clojure\.core/apply #=\([^ ()]+\.\) nil\)" txt))
      (is (= "a1" (read-string txt)))))
  (testing "fn form with own metadata: thunk, so the metadata is kept"
    (let [txt (binding [*print-dup* true]
                (pr-str (pinned-const '(dev.erdos.pin/pin ^{:k 1} (fn [x] x)))))]
      (is (re-find #"clojure\.core/apply" txt))
      (is (= 1 (:k (meta (read-string txt))))))))

(deftest fn-metadata-preserved
  (let [mk (fn [] (pin ^{:k 1} (fn [x] x)))]
    (is (identical? (mk) (mk)))
    (is (= 1 (:k (meta (mk)))))))

(deftest type-hints-survive
  (let [mk (fn [] (pin (fn [^String s] (.length s))))]
    (is (= 3 ((mk) "abc")))))

(defn- reflection-warnings
  "Reflection warnings printed while compiling `form`."
  [form]
  (let [w (java.io.StringWriter.)]
    (binding [*warn-on-reflection* true, *err* (java.io.PrintWriter. w)]
      (eval form))
    (re-seq #"Reflection warning.*" (str w))))

(deftest type-hint-on-pinned-value
  (testing "a hint on the pin form is used for interop"
    (is (empty? (reflection-warnings '(fn [] (.length ^String (dev.erdos.pin/pin (str "abc")))))))
    (is (= 3 ((eval '(fn [] (.length ^String (dev.erdos.pin/pin (str "abc")))))))))
  (testing "a hint via the reader tag"
    (is (empty? (reflection-warnings (read-string "(fn [] (.length ^String #pin (str \"abc\")))")))))
  (testing "no hint: Object, not the internal reify class"
    (is (some #(re-find #"java\.lang\.Object" %)
              (reflection-warnings '(fn [] (.length (dev.erdos.pin/pin (str "abc"))))))))
  (testing "a hint on the pinned form is used for interop"
    (is (empty? (reflection-warnings '(fn [] (.length (dev.erdos.pin/pin ^String (str "abc")))))))
    (is (empty? (reflection-warnings (read-string "(fn [] (.length #pin ^String (str \"abc\")))")))))
  (testing "a hint on the pinned form via #pin-lazy"
    (is (empty? (reflection-warnings (read-string "(fn [] (.length #pin-lazy ^String (str \"abc\")))"))))
    (is (= 3 ((eval (read-string "(fn [] (.length #pin-lazy ^String (str \"abc\")))"))))))
  (testing "the outer hint wins over the inner one"
    (is (empty? (reflection-warnings '(fn [] (.length ^String (dev.erdos.pin/pin ^Object (str "abc"))))))))
  (testing "a hinted value still is shared"
    (let [mk (fn [] ^String (pin (str "a" 1)))]
      (is (identical? (mk) (mk))))
    (let [mk (fn [] (pin ^String (str "a" 1)))]
      (is (identical? (mk) (mk))))))

(defn reader-tagged [] #pin (fn [x] (* 2 x)))
(defn reader-const [] #pin (str "k" 1))

(deftest reader-tag
  (is (identical? (reader-tagged) (reader-tagged)))
  (is (= 4 ((reader-tagged) 2)))
  (is (identical? (reader-const) (reader-const)))
  (is (= "k1" (reader-const)))
  (is (= '#{y} (captured-locals (read-string "(fn [y] #pin (fn [x] (+ x y)))")))))

(def lazy-calls (atom 0))

(defn lazy-value [] #pin-lazy (do (swap! lazy-calls inc) (Object.)))
(defn lazy-twin [] #pin-lazy (Object.))

(deftest pin-lazy-reader
  (testing "reader emits pin-lazy call"
    (is (= '(dev.erdos.pin/pin-lazy (f x))
           (dev.erdos.pin/pin-lazy-reader '(f x)))))
  (testing "pin-lazy expands to (deref (pin (delay X)))"
    (is (= '(clojure.core/deref (dev.erdos.pin/pin (clojure.core/delay (f x))))
           (macroexpand-1 '(dev.erdos.pin/pin-lazy (f x))))))
  (testing "not evaluated at load, evaluated once on first use, then shared"
    (is (zero? @lazy-calls))
    (let [v (lazy-value)]
      (is (= 1 @lazy-calls))
      (is (identical? v (lazy-value)))
      (is (= 1 @lazy-calls))))
  (testing "each call site has its own value"
    (is (not (identical? (lazy-twin) (lazy-value)))))
  (testing "locals are rejected like with #pin"
    (is (= '#{y} (captured-locals (read-string "(fn [y] #pin-lazy (inc y))"))))))

(deftest quoted-forms-are-not-expanded
  (testing "a quoted macro call stays data"
    (let [mk (fn [] (pin '(when true 1)))]
      (is (= '(when true 1) (mk)))))
  (testing "a macro whose expansion quotes its own call (spec)"
    (let [mk (fn [] (pin (s/coll-of int? :kind vector?)))]
      (is (identical? (mk) (mk)))
      (is (s/valid? (mk) [1 2]))
      (is (not (s/valid? (mk) [1 :a])))))
  (testing "locals inside a quoted form are still not captures, but outside are"
    (is (= '#{y} (captured-locals '(fn [y] (dev.erdos.pin/pin (list 'a y))))))))

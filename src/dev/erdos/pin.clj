(ns dev.erdos.pin
  "Share noncapturing lambdas and other closed forms as a single instance per call site.")

(defn- captured [form locals]
  (letfn [(walk-all [forms bound]
            (into #{} (mapcat #(walk % bound)) forms))
          (walk-arity [[params & body] bound]
            (walk-all body (into bound (remove '#{&}) params)))
          (walk-fn [[_ & more] bound]
            (let [[nm & arities] (if (symbol? (first more)) more (cons nil more))
                  arities (if (vector? (first arities)) [arities] arities)]
              (into #{} (mapcat #(walk-arity % (conj bound nm))) arities)))
          (walk-let [[_ bindings & body] bound]
            (let [[bound acc] (reduce (fn [[bound acc] [b init]]
                                        [(conj bound b) (into acc (walk init bound))])
                                      [bound #{}]
                                      (partition 2 bindings))]
              (into acc (walk-all body bound))))
          (walk-letfn [[_ bindings & body] bound]
            (walk-all (concat (take-nth 2 (rest bindings)) body)
                      (into bound (take-nth 2 bindings))))
          (walk-dot [[_ target member & args] bound]
            (walk-all (cons target (if (seq? member) (rest member) args)) bound))
          (walk [form bound]
            (cond
              (symbol? form) (if (and (locals form) (not (bound form))) #{form} #{})
              (seq? form)
              (let [form (macroexpand form)]
                (if-not (seq? form)
                  (walk form bound)
                  (case (first form)
                    .            (walk-dot form bound)
                    catch        (let [[_ _ e & body] form] (walk-all body (conj bound e)))
                    fn*          (walk-fn form bound)
                    (let* loop*) (walk-let form bound)
                    letfn*       (walk-letfn form bound)
                    (quote var)  #{}
                    (walk-all form bound))))
              (coll? form) (walk-all form bound)
              :else #{}))]
    (walk form #{})))

(definterface Pinned)

(defmethod print-dup Pinned [x ^java.io.Writer w]
  (.write w "#=")
  (.write w (str x)))

(defn- plain-fn-form? [form]
  (and (seq? form)
       (contains? '#{fn fn* clojure.core/fn} (first form))
       (empty? (dissoc (meta form) :line :column :file :end-line :end-column))))

(defn- tagged [x tag]
  (let [local (with-meta (gensym "pinned") {:tag (or tag 'java.lang.Object)})]
    `(let* [~local ~x] ~local)))

(defn- pin-clj [form-meta form]
  (let [fn? (plain-fn-form? form)
        cls (class (eval (if fn? form `(fn [] ~form))))]
    ; cls is captured so that weak ref to its classloader stays available.
    (-> (reify Pinned Object
          (toString [_]
            (let [ctor (str "(" (.getName cls) ".)")]
              (if fn? ctor (str "(clojure.core/apply #=" ctor " nil)")))))
        (tagged (or (:tag form-meta) (:tag (meta form)))))))

(defmacro pin
  "Pins a form into a single cached top level definition.
   Also available as the reader tag #pin."
  [form]
  (if (:ns &env)
    form ; NOP for CLJS
    (do
      (when-let [caps (seq (captured form (set (keys &env))))]
        (throw (ex-info "pin form must not reference locals" {:locals caps})))
      (pin-clj (meta &form) form))))

(defmacro pin-lazy [form]
  (if (:ns &env)
    form ; NOP for CLJS
    (with-meta `@(pin (delay ~form)) (meta form))))

(defn pin-reader [form]
  `(pin ~form))

(defn pin-lazy-reader [form]
  `(pin-lazy ~form))


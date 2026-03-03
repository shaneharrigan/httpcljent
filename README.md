# httpcljent

Small HTTP client for Clojure (JVM) and ClojureScript (browser).

- JVM: implemented on top of `java.net.http.HttpClient`
- CLJS: implemented on top of `fetch`

Status: early (API may change until `1.0.0`).

## Install

`deps.edn`:

```clojure
{:deps {io.github.shaneharrigan/httpcljent {:mvn/version "0.1.0"}}}
```

## Usage (JVM)

### Simple requests

```clojure
(require '[httpcljent.http :as http])

(http/get "https://example.com")
;; => {:status 200, :headers {"content-type" "..."}, :body "...", :url "https://example.com"}

(http/request {:method :post
               :url "https://httpbin.org/post"
               :query-params {:a 1 :b ["x" "y"]}
               :headers {"x-test" "ok"}
               :body "hello"})
```

### Client defaults

```clojure
(def c
  (http/client {:headers {"user-agent" "httpcljent"}
                :timeout-ms 5000
                :throw? true
                :as :string}))

(http/get c "https://example.com")
(http/post c "https://example.com" {:body "hi"})
```

### JSON

Request JSON:

```clojure
(http/post "https://httpbin.org/post" {:json {:hello "world"}})
```

Response JSON:

```clojure
(http/get "https://httpbin.org/json" {:as :json})
;; => {:body {:slideshow ...} ...}
```

### Forms

```clojure
(http/post "https://httpbin.org/post" {:form-params {:a 1 :b "two"}})
```

### Multipart (JVM)

```clojure
(http/post "https://httpbin.org/post"
           {:multipart [{:name "a" :content "1"}
                        {:name "file"
                         :filename "hello.txt"
                         :content-type "text/plain"
                         :content "hello"}]})
```

### Streaming response (JVM)

```clojure
(let [{:keys [body]} (http/get "https://example.com/big" {:as :stream})]
  (with-open [in ^java.io.InputStream body]
    (.readNBytes in 16)))
```

## Usage (ClojureScript - browser)

```clojure
(ns my.app
  (:require [httpcljent.http :as http]
            [clojure.core.async :as async]))

(async/go
  (let [result (async/<! (http/request-async {:url "https://example.com" :as :string}))]
    (if-let [resp (:ok result)]
      (js/console.log "status" (:status resp))
      (js/console.error "error" (:error result)))))
```

Notes:

- `:multipart` in browsers uses `FormData` and does not set `Content-Type` manually.
- `:as :stream` returns the `ReadableStream` from the fetch response.

## Error handling

By default, `:throw?` is true.

- Sync `request` throws `ExceptionInfo` when `:status >= 400`
- `request-async` never throws; it puts `{:error ex}` on the channel

To handle non-2xx/3xx responses yourself:

```clojure
(http/get "https://example.com/missing" {:throw? false})
```

## Development

Run tests:

```bash
clojure -M:test
```

Build jar:

```bash
clojure -T:build jar
```

Install to local Maven:

```bash
clojure -T:build install
```

Deploy to Clojars:

```bash
clojure -T:build deploy
```

## Design goals

- Small surface area
- Request maps in / response maps out
- No opinionated middleware stack (bring your own)

## Non-goals (for now)

- Node.js ClojureScript support
- Automatic coercion beyond basic JSON helper support
- Full streaming request bodies

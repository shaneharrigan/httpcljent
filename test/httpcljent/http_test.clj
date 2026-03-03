(ns httpcljent.http-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.core.async :as async]
            [clojure.string :as str]
            [httpcljent.http :as http])
  (:import (com.sun.net.httpserver HttpServer HttpHandler)
           (java.net InetSocketAddress)
           (java.nio.charset StandardCharsets)))

(defn- bytes->str [^bytes b]
  (String. b StandardCharsets/UTF_8))

(defn- start-server! [handler]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/" (reify HttpHandler
                                 (handle [_ exchange]
                                   (handler exchange))))
    (.start server)
    server))

(defn- stop-server! [^HttpServer server]
  (.stop server 0))

(defn- server-url [^HttpServer server]
  (let [port (.getPort (.getAddress server))]
    (str "http://127.0.0.1:" port "/")))

(deftest request-basic
  (let [server (start-server!
                (fn [exchange]
                  (let [path (.getPath (.getRequestURI exchange))]
                    (cond
                      (= "/json" path)
                      (let [resp "{\"ok\":true,\"n\":1,\"msg\":\"hi\"}"
                            resp-bytes (.getBytes resp StandardCharsets/UTF_8)]
                        (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
                        (.sendResponseHeaders exchange 200 (alength resp-bytes))
                        (with-open [os (.getResponseBody exchange)]
                          (.write os resp-bytes)))

                      (= "/stream" path)
                      (let [resp (apply str (repeat 1024 "x"))
                            resp-bytes (.getBytes resp StandardCharsets/UTF_8)]
                        (.add (.getResponseHeaders exchange) "Content-Type" "text/plain")
                        (.sendResponseHeaders exchange 200 (alength resp-bytes))
                        (with-open [os (.getResponseBody exchange)]
                          (.write os resp-bytes)))

                      (= "/bad" path)
                      (do
                        (.sendResponseHeaders exchange 400 -1)
                        (.close exchange))

                      (= "/" path)
                      (let [qs (.getRawQuery (.getRequestURI exchange))
                            method (.getRequestMethod exchange)
                            headers (.getRequestHeaders exchange)
                            x-default (.getFirst headers "X-Default")
                            x-override (.getFirst headers "X-Override")
                            ct (.getFirst headers "Content-Type")
                            body-bytes (.readAllBytes (.getRequestBody exchange))
                            resp (str "method=" method "\n"
                                      "qs=" (or qs "") "\n"
                                      "x-default=" (or x-default "") "\n"
                                      "x-override=" (or x-override "") "\n"
                                      "content-type=" (or ct "") "\n"
                                      "body=" (bytes->str body-bytes))
                            resp-bytes (.getBytes resp StandardCharsets/UTF_8)]
                        (.add (.getResponseHeaders exchange) "Content-Type" "text/plain")
                        (.sendResponseHeaders exchange 200 (alength resp-bytes))
                        (with-open [os (.getResponseBody exchange)]
                          (.write os resp-bytes)))

                      :else
                      (do
                        (.sendResponseHeaders exchange 404 -1)
                        (.close exchange))))))
        url (server-url server)]
    (try
      (testing "query params and string body"
        (let [resp (http/request {:method :post
                                  :url url
                                  :query-params {:a 1 :b "two" :c ["x" "y"]}
                                  :headers {"X-Test" "ok"}
                                  :body "hello"})]
          (is (= 200 (:status resp)))
          (is (str/includes? (:body resp) "method=POST"))
          (is (str/includes? (:body resp) "body=hello"))
          (is (re-find #"qs=.*a=1" (:body resp)))
          (is (re-find #"qs=.*b=two" (:body resp)))
          (is (re-find #"qs=.*c=x" (:body resp)))
          (is (re-find #"qs=.*c=y" (:body resp)))))

      (testing "client defaults merge headers"
        (let [c (http/client {:headers {"X-Default" "1"}})
              resp (http/get c url {:headers {"X-Override" "2"}})]
          (is (= 200 (:status resp)))
          (is (str/includes? (:body resp) "x-default=1"))
          (is (str/includes? (:body resp) "x-override=2"))))

      (testing ":as :json parses JSON response"
        (let [resp (http/get (str url "json") {:as :json})]
          (is (= 200 (:status resp)))
          (is (= true (get-in resp [:body :ok])))
          (is (= 1 (get-in resp [:body :n])))
          (is (= "hi" (get-in resp [:body :msg])))))

      (testing ":json request body sets content-type and encodes"
        (let [resp (http/post url {:json {:hello "world"}})
              body (:body resp)]
          (is (str/includes? body "content-type=application/json"))
          (is (str/includes? body "\"hello\""))
          (is (str/includes? body "\"world\""))))

      (testing ":form-params encodes urlencoded body"
        (let [resp (http/post url {:form-params {:a 1 :b "two"}})
              body (:body resp)]
          (is (str/includes? body "content-type=application/x-www-form-urlencoded"))
          (is (re-find #"body=.*a=1" body))
          (is (re-find #"body=.*b=two" body))))

      (testing ":multipart builds multipart/form-data body"
        (let [resp (http/post url {:multipart [{:name "a" :content "1"}
                                               {:name "b" :filename "x.txt" :content-type "text/plain" :content "hi"}]})
              body (:body resp)]
          (is (re-find #"content-type=multipart/form-data; boundary=" body))
          (is (str/includes? body "Content-Disposition: form-data; name=\"a\""))
          (is (str/includes? body "Content-Disposition: form-data; name=\"b\"; filename=\"x.txt\""))
          (is (str/includes? body "Content-Type: text/plain"))
          (is (str/includes? body "hi"))))

      (testing ":as :stream returns InputStream"
        (let [resp (http/get (str url "stream") {:as :stream})]
          (with-open [stream ^java.io.InputStream (:body resp)]
            (let [bytes (. stream readNBytes 8)]
              (is (= 200 (:status resp)))
              (is (= "xxxxxxxx" (bytes->str bytes)))))))

      (testing "throw? false does not throw on 404"
        (let [resp (http/request {:method :get
                                  :url (str url "nope")
                                  :throw? false})]
          (is (= 404 (:status resp)))))

      (testing "request-async returns {:ok resp}"
        (let [c (http/client {:headers {"X-Default" "1"}})
              result (async/<!! (http/request-async c {:method :get :url url}))]
          (is (= 200 (get-in result [:ok :status])))
          (is (str/includes? (get-in result [:ok :body]) "x-default=1"))))

      (testing "request-async returns {:error ex} for HTTP error when throw? true"
        (let [result (async/<!! (http/request-async {:method :get :url (str url "bad")}))]
          (is (instance? clojure.lang.ExceptionInfo (:error result)))))

      (finally
        (stop-server! server)))))

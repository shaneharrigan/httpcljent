(ns httpcljent.core-test
  (:require [clojure.test :refer [deftest is]]
            [httpcljent.core :as core]))

(deftest hello-test
  (is (= :httpcljent (core/hello))))

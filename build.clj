(ns build
  (:require [clojure.tools.build.api :as b]))

(def lib 'io.github.shaneharrigan/httpcljent)
(def default-version "0.1.0")
(def class-dir "target/classes")
(def basis (b/create-basis {:project "deps.edn"}))
(def repo-url "https://github.com/shaneharrigan/httpcljent")

(defn clean [_]
  (b/delete {:path "target"}))

(defn jar
  [{:keys [version]
    :or {version default-version}}]
  (clean nil)
  (b/write-pom {:class-dir class-dir
                :lib lib
                :version version
                :basis basis
                :src-dirs ["src"]
                :pom-data [[:description "A small HTTP client for Clojure (JVM) and ClojureScript (browser)."]
                           [:url repo-url]
                           [:licenses
                            [:license
                             [:name "Eclipse Public License - v 2.0"]
                             [:url "https://www.eclipse.org/legal/epl-2.0/"]]]
                           [:scm
                            [:url repo-url]
                            [:connection "scm:git:https://github.com/shaneharrigan/httpcljent.git"]
                            [:developerConnection "scm:git:git@github.com:shaneharrigan/httpcljent.git"]]]})
  (b/copy-dir {:src-dirs ["src"]
               :target-dir class-dir})
  (let [jar-file (format "target/%s-%s.jar" (name lib) version)
        pom-file (b/pom-path {:class-dir class-dir :lib lib})]
    (b/jar {:class-dir class-dir
            :jar-file jar-file})
    {:jar jar-file
     :pom pom-file
     :version version}))

(defn install
  "Builds the jar and installs it to the local Maven repo."
  [{:keys [version]
    :or {version default-version}
    :as opts}]
  (let [{:keys [jar]} (jar opts)]
    (b/install {:basis basis
                :lib lib
                :version version
                :jar-file jar
                :class-dir class-dir})
    {:installed jar
     :version version}))

(defn deploy
  "Builds the jar and deploys it to Clojars.

  Expects credentials via env vars used by deps-deploy (commonly CLOJARS_USERNAME/CLOJARS_PASSWORD
  or a token depending on your setup)."
  [{:keys [version]
    :or {version default-version}
    :as opts}]
  (let [{:keys [jar pom]} (jar opts)
        deploy-fn (requiring-resolve 'deps-deploy.deps-deploy/deploy)]
    (deploy-fn {:installer :remote
                :artifact jar
                :pom-file pom})
    {:deployed jar
     :version version}))

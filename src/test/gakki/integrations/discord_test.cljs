(ns gakki.integrations.discord-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [gakki.integrations.discord :as discord]))

(defn- error [message & {:as props}]
  (doto (js/Error. message)
    (aset "body" (clj->js (:body props)))
    (aset "code" (:code props))))

(deftest classify-voice-error-test
  (testing "invalid_client is an actionable, flagged error"
    (let [{:keys [level flag? message]}
          (discord/classify-voice-error
           (error "401" :body {:error "invalid_client"}) false)]
      (is (= :error level))
      (is (true? flag?))
      (is (str/includes? message "Reset"))
      (is (str/includes? message "GAKKI_DISCORD_OAUTH_SECRET"))
      (is (str/includes? message "rebuild"))))

  (testing "other credential errors are flagged"
    (let [{:keys [level flag? message]}
          (discord/classify-voice-error
           (error "400" :body {:error "invalid_grant"}) false)]
      (is (= :error level))
      (is (true? flag?))
      (is (str/includes? message "invalid_grant"))))

  (testing "connection closed is transient"
    (let [{:keys [level flag?]}
          (discord/classify-voice-error (error "connection closed") false)]
      (is (= :debug level))
      (is (false? flag?))))

  (testing "stale clients never flag or log errors"
    (let [{:keys [level flag?]}
          (discord/classify-voice-error
           (error "401" :body {:error "invalid_client"}) true)]
      (is (= :debug level))
      (is (false? flag?))))

  (testing "generic RPC errors are reported without flagging"
    (let [{:keys [level flag? message]}
          (discord/classify-voice-error
           (error "User denied" :code 5001) false)]
      (is (= :error level))
      (is (false? flag?))
      (is (str/includes? message "volume ducking disabled"))
      (is (str/includes? message "User denied"))
      (is (str/includes? message "5001")))))

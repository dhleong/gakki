(ns gakki.integrations.discord-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [applied-science.js-interop :as j]
            [clojure.string :as str]
            [gakki.integrations.discord :as discord]))

(defn- ->error [message & {:as props}]
  (doto (js/Error. message)
    (j/assoc! :body (clj->js (:body props))
              :code (:code props))))

(deftest classify-voice-error-test
  (testing "credential errors are actionable, non-retryable errors"
    (doseq [body-error ["invalid_client" "unauthorized_client" "invalid_scope"]]
      (let [{:keys [level retryable? message]}
            (discord/classify-voice-error
             (->error "400" :body {:error body-error})
             {:stale? false})]
        (is (= :error level))
        (is (not retryable?))
        (is (str/includes? message body-error))
        (is (str/includes? message "Reset"))
        (is (str/includes? message "GAKKI_DISCORD_OAUTH_SECRET"))
        (is (str/includes? message "rebuild")))))

  (testing "transient body errors are reported as retryable"
    (doseq [body-error ["invalid_grant" "server_error" "temporarily_unavailable"]]
      (let [{:keys [level retryable? message]}
            (discord/classify-voice-error
             (->error "400" :body {:error body-error})
             {:stale? false})]
        (is (= :error level))
        (is (true? retryable?))
        (is (str/includes? message body-error)))))

  (testing "connection closed is transient"
    (let [{:keys [level retryable?]}
          (discord/classify-voice-error (->error "connection closed") {:stale? false})]
      (is (= :debug level))
      (is (true? retryable?))))

  (testing "stale clients are retryable and never log errors"
    (let [{:keys [level retryable?]}
          (discord/classify-voice-error
           (->error "401" :body {:error "invalid_client"})
           {:stale? true})]
      (is (= :debug level))
      (is (true? retryable?))))

  (testing "generic RPC errors are reported as retryable"
    (let [{:keys [level retryable? message]}
          (discord/classify-voice-error
           (->error "User denied" :code 5001)
           {:stale? false})]
      (is (= :error level))
      (is (true? retryable?))
      (is (str/includes? message "volume ducking disabled"))
      (is (str/includes? message "User denied"))
      (is (str/includes? message "5001")))))

(deftest disconnect-test
  (let [state-atom @#'discord/client-state
        original @state-atom
        config {:suppress-in-voice? true}
        base {:config config
              :voice-auth-failed? true
              :last-state "VOICE_CONNECTED"}
        clear-calls (atom 0)
        client-calls (atom [])
        client #js {:removeAllListeners (fn [event] (swap! client-calls conj [:removeAllListeners event]))
                    :destroy (fn [] (swap! client-calls conj [:destroy]))}]
    (try
      (testing "disconnect with a client tears it down and clears voice-connected"
        (with-redefs [discord/clear-voice-connected! (fn [] (swap! clear-calls inc))]
          (reset! state-atom (assoc base :client client :retry-timeout nil :voice-ready? true))
          (#'discord/disconnect {:connecting? true})
          (is (= {:config config
                  :voice-auth-failed? true
                  :last-state "VOICE_CONNECTED"
                  :connecting? true}
                 @state-atom))
          (is (= 1 @clear-calls))
          (is (= [[:removeAllListeners "disconnected"] [:destroy]] @client-calls))))

      (testing "disconnect without a client does not clear voice-connected"
        (with-redefs [discord/clear-voice-connected! (fn [] (swap! clear-calls inc))]
          (reset! clear-calls 0)
          (reset! state-atom base)
          (#'discord/disconnect {:connecting? false})
          (is (= (assoc base :connecting? false) @state-atom))
          (is (= 0 @clear-calls))))
      (finally
        (reset! state-atom original)))))

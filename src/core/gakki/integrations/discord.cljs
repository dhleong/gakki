(ns gakki.integrations.discord
  (:require [applied-science.js-interop :as j]
            [archetype.util :refer [>evt]]
            ["discord-rpc" :rename {Client DiscordClient}]
            [promesa.core :as p]
            [gakki.const :as const]
            [gakki.util.logging :as log]))

(def ^:private scopes #js ["rpc" "rpc.voice.read"])
(def ^:private redirect-uri "http://127.0.0.1")

(def ^:private max-retries 5)
(def ^:private not-running-retry-delay 5000)
(def ^:private connect-error-retry-delay 5000)

(defonce ^:private client-state (atom nil))

(declare set-state!)

; ======= events ==========================================

(defn- on-voice-connect-status-update [ev]
  (when-not (= false (:suppress-in-voice? (:config @client-state)))
    (case (j/get ev :state)
      "DISCONNECTED" (>evt [:integrations/set-remove :voice-connected :discord])
      "VOICE_CONNECTED" (>evt [:integrations/set-add :voice-connected :discord])

      ; ignore:
      nil)))

(defn- clear-voice-connected! []
  (>evt [:integrations/set-remove :voice-connected :discord]))

(defn classify-voice-error
  "Decide how to report a failure of the voice setup chain. Returns
   {:level :debug|:error, :retryable? bool, :message str}; `:retryable?` false
   means the failure is a credential problem that retrying will not fix."
  [e stale?]
  (let [message (j/get e :message)
        body-error (j/get-in e [:body :error])]
    (cond
      (or stale? (= "connection closed" message))
      {:level :debug
       :retryable? true
       :message (str "Discord voice setup interrupted: " message)}

      (= "invalid_client" body-error)
      {:level :error
       :retryable? false
       :message (str "Discord rejected the OAuth client secret (invalid_client);"
                     " volume ducking is disabled. Reset the secret in the"
                     " Discord developer portal, update GAKKI_DISCORD_OAUTH_SECRET,"
                     " and rebuild gakki (the secret is compiled in).")}

      body-error
      {:level :error
       :retryable? (not (contains? #{"unauthorized_client" "invalid_scope"} body-error))
       :message (str "Discord rejected the voice authorization (" body-error ");"
                     " volume ducking is disabled. Check GAKKI_DISCORD_OAUTH_SECRET"
                     " and rebuild gakki.")}

      :else
      {:level :error
       :retryable? true
       :message (str "Discord voice integration unavailable; volume ducking disabled"
                     " (" (j/get e :code) " " message ")")})))

; ======= connection management / init ====================

(defn- disconnect [{:keys [connecting?]}]
  (let [{:keys [^DiscordClient client retry-timeout]} @client-state]
    (when client
      (.removeAllListeners client "disconnected")
      (.destroy client)
      (clear-voice-connected!))
    (when retry-timeout
      (js/clearTimeout retry-timeout))
    (swap! client-state
           (fn [state]
             (-> (select-keys state [:last-state :config :voice-auth-failed?])
                 (assoc :connecting? connecting?))))))

(defn- seed-voice-state! [channel]
  (when-not (= false (:suppress-in-voice? (:config @client-state)))
    (if (some? channel)
      (>evt [:integrations/set-add :voice-connected :discord])
      (clear-voice-connected!))))

(defn- setup-voice! [^DiscordClient client]
  (let [current? #(identical? client (:client @client-state))]
    (-> (p/let [token (.authorize client #js {:clientSecret const/discord-oauth-secret
                                              :prompt "none"
                                              :redirectUri redirect-uri
                                              :scopes scopes})
                _ (.authenticate client token)
                _ (.subscribe client "VOICE_CONNECTION_STATUS")
                channel (.request client "GET_SELECTED_VOICE_CHANNEL" #js {})]
          (when (current?)
            (swap! client-state assoc :voice-ready? true)
            (seed-voice-state! channel)))
        (p/catch (fn [e]
                   (let [stale? (not (current?))
                         {:keys [level retryable? message]} (classify-voice-error e stale?)]
                     (when (and (not retryable?) (not stale?))
                       (swap! client-state assoc :voice-auth-failed? true))
                     (if (= :error level)
                       (log/error message)
                       (log/debug message))))))))

(declare ^:private retry-connect)

(defn- try-connect
  ([] (try-connect 0 nil))
  ([retry-count state]
   (disconnect {:connecting? true})

   (-> (p/let [^DiscordClient client (DiscordClient. #js {:transport "ipc"})
               result (.login client
                              #js {:clientId const/discord-app-id})]
         (log/debug "Discord logged in: " result)
         (when (= :rpc-timed-out state)
           (log/fixed "Discord connection established!"))
         (swap! client-state assoc
                :connecting? false
                :ready? true
                :client client)

         (doto client
           (.once "disconnected"
                  (fn []
                    (log/debug "Lost connection to discord; reconnecting later")
                    (clear-voice-connected!)
                    (retry-connect 0)))

           (.on "VOICE_CONNECTION_STATUS"
                (fn on-voice-state [ev]
                  (on-voice-connect-status-update ev))))

         (when-let [last-state (:last-state @client-state)]
           (set-state! last-state))

         (cond
           (empty? const/discord-oauth-secret)
           (log/debug "Discord voice ducking needs GAKKI_DISCORD_OAUTH_SECRET at build time")

           (not (:voice-auth-failed? @client-state))
           (setup-voice! client)))

       (p/catch (j/fn [^:js {:keys [code message] :as e}]
                  (cond
                    ; Probably, Discord is just not running
                    (or (= "ECONNREFUSED" code)
                        (= "Could not connect" message))
                    (retry-connect 0 state)

                    (= "RPC_CONNECTION_TIMEOUT" message)
                    (do (log/debug "Discord: RPC_CONNECTION_TIMEOUT")
                        (when-not (= :rpc-timed-out state)
                          (log/error "Discord connection timed out;"
                                     "consider restarting it? Retrying..."))
                        (retry-connect 0 :rpc-timed-out))

                    ; This is thrown by the RPC client if the connection was
                    ; closed before receiving any READY payload; *probably*
                    ; the app is still starting up.
                    (and (< retry-count max-retries)
                         (= "connection closed" message))
                    (retry-connect (inc retry-count) state)

                    :else
                    (do
                      (swap! client-state assoc
                             :connecting? false
                             :reason :gave-up
                             :code code
                             :message message)
                      (log/error "Connecting to Discord"
                                 "\ncode:" code
                                 "\nretry-count: " retry-count
                                 e))))))))

(defn- retry-connect
  ([retry-count] (retry-connect retry-count nil))
  ([retry-count state]
   (when (> retry-count 0)
     (log/debug "Retry connection @ attempt" retry-count "; state=" state))

   (swap! client-state assoc
          :connecting? false
          :client nil
          :retry-timeout (js/setTimeout
                          #(try-connect retry-count state)
                          (if (= 0 retry-count)
                            not-running-retry-delay
                            connect-error-retry-delay)))))

; ======= public interface ================================

(defn- format-state [{:keys [item state]}]
  ; TODO: If we can get the current playback progress, we
  ; should subtract it from start-timestamp to build a proper progress bar
  (when (= :playing state)
    ; NOTE: AFAICT there's no way to properly indicate a
    ; "stopped" state? We're omitting the timestamp but discord
    ; still renders a ticking-up duration... so for now we just
    ; clear the activity when not playing
    (let [start-timestamp (js/Date.now)]
      #js {:type 2 ; "Listening"

           ; 1 = :state
           ; 2 = :details
           :statusDisplayType 1

           :details (:title item)
           :state (str (:artist item)
                       (when (= :paused state)
                         " [paused]"))
           :startTimestamp (when (= :playing state)
                             start-timestamp)
           :endTimestamp (when (= :playing state)
                           (when-some [s (:duration item)]
                             (+ start-timestamp (* 1000 s))))
           :largeImageKey (let [url (:image-url item)]
                            (when (and url
                                       (< (count url) 300))
                              url))

           :instance false})))

(defn set-state! [full-state]
  (let [{:keys [config]} (swap! client-state assoc :last-state full-state)]
    (when-not (false? (:share-activity? config))
      (when-let [^DiscordClient client (:client @client-state)]
        (let [formatted (format-state full-state)]
          #_{:clj-kondo/ignore [:inline-def :unused-private-var]}
          (def ^:private last-formatted-state formatted)
          (->
           (if formatted
             (.setActivity client formatted)
             (.clearActivity client))
           (p/catch (fn [e]
                      (log/debug "Failed to set discord status" e)))))))))

(defn configure!
  "Expects a map:
    {:share-activity? bool  ; if `false`, disables activity sharing
     :suppress-in-voice? bool ; if `false`, disables volume suppression in voice
     }"
  [config]
  (when-not (empty? const/discord-app-id)
    (let [state (swap! client-state
                       (fn [state]
                         (cond-> (assoc state :config config)
                           config (dissoc :voice-auth-failed?))))
          ^DiscordClient client (:client state)]
      (cond
        (nil? config) (do (disconnect {:connecting? false})
                          (clear-voice-connected!))

        (not (or client
                 (:retry-timeout state)
                 (:connecting? state)))
        (try-connect)

        ; reconnecting:
        (not client) nil

        ;; already connected; reconfigure:

        :else
        (do
          (if (false? (:share-activity? config))
            (.clearActivity client)
            (set-state! (:last-state state)))

          (when (false? (:suppress-in-voice? config))
            (>evt [:integrations/set-remove :voice-connected :discord]))

          (when (and (:voice-ready? state)
                     (not (false? (:suppress-in-voice? config))))
            (-> (p/let [channel (.request client "GET_SELECTED_VOICE_CHANNEL" #js {})]
                  (when (identical? client (:client @client-state))
                    (seed-voice-state! channel)))
                (p/catch (fn [e]
                           (log/debug "Failed to query Discord voice channel" e))))))))))

#_:clj-kondo/ignore
(comment

  (set-state! (:last-state @client-state))

  (set-now-playing!
   @(re-frame.core/subscribe [:player/item]))

  (p/let [resp (set-now-playing!
                {:title "Test"
                 :artist "Foo"})]
    (println resp)))

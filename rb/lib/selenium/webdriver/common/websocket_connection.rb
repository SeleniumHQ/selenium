# frozen_string_literal: true

# Licensed to the Software Freedom Conservancy (SFC) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The SFC licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

require 'websocket'

module Selenium
  module WebDriver
    # @api private
    class WebSocketConnection
      CONNECTION_ERRORS = [
        Errno::ECONNRESET, # connection is aborted (browser process was killed)
        Errno::EPIPE, # broken pipe (browser process was killed)
        Errno::EBADF, # file descriptor already closed (double-close or GC)
        IOError, # Ruby socket read/write after close
        EOFError # socket reached EOF after remote closed cleanly
      ].freeze

      RESPONSE_WAIT_TIMEOUT = 30
      RESPONSE_WAIT_INTERVAL = 0.1

      MAX_LOG_MESSAGE_SIZE = 9999

      # JSON's default of 100 is reached by a script value only ~48 arrays deep. Much past 500, rendering
      # a frame for the debug log can exhaust a thread's stack, which Ruby 4.0 does not survive.
      MAX_JSON_NESTING = 500

      # websocket-ruby defaults to a 20MB limit and silently drops larger
      # frames, which can stall the listener. CDP payloads (e.g. large data:
      # URLs) can exceed that, so raise the ceiling for our connections.
      # The gem only exposes the limit as process-global state, so it is
      # raised (never lowered) and not restored on close - concurrent
      # connections share the value. Other bindings rely on their own
      # websocket clients' limits; this constant only affects websocket-ruby.
      MAX_FRAME_SIZE = 100 * 1024 * 1024 # 100MB

      def initialize(url:)
        @callback_threads = ThreadGroup.new

        @callbacks_mtx = Mutex.new
        @event_receiver_mtx = Mutex.new
        @messages_mtx = Mutex.new
        @closing_mtx = Mutex.new
        @write_mtx = Mutex.new

        @closing = false
        @session_id = nil
        @url = url
        @before_send = []

        apply_frame_size_limit
        process_handshake
        @socket_thread = attach_socket_listener
      end

      # Idempotent: the listener may already have initiated shutdown (see
      # #frame_dropped?), so always close the socket and join threads rather
      # than short-circuiting on @closing.
      def close
        close_socket

        # Let threads unwind instead of calling exit
        @socket_thread&.join(0.5) unless @socket_thread == Thread.current
        @callback_threads.list.each do |thread|
          thread.join(0.5)
        rescue StandardError => e
          WebDriver.logger.debug "Failed to join thread during close: #{e.class}: #{e.message}", id: :ws
        end
      end

      # The receiver of every event payload, attached by the first caller to pass a factory.
      # Assigned before @closing is checked so a close racing the attach still closes it.
      def event_receiver(&factory)
        @event_receiver_mtx.synchronize do
          @event_receiver ||= factory&.call
          @event_receiver&.close if @closing
          @event_receiver
        end
      end

      def callbacks
        @callbacks ||= Hash.new { |callbacks, event| callbacks[event] = [] }
      end

      def add_callback(event, &block)
        @callbacks_mtx.synchronize do
          callbacks[event] << block
          block.object_id
        end
      end

      def remove_callback(event, id)
        @callbacks_mtx.synchronize do
          return if @closing

          callbacks_for_event = callbacks[event]
          return if callbacks_for_event.reject! { |cb| cb.object_id == id }

          ids = callbacks_for_event.map(&:object_id)
          raise Error::WebDriverError, "Callback with ID #{id} does not exist for event #{event}: #{ids}"
        end
      end

      # Callables given each command's payload before it is sent; one may raise to refuse it
      attr_reader :before_send

      # Replaces how long the commands sent in the block wait for a reply, in seconds; nil waits indefinitely.
      # Kept per thread, since callbacks send commands from their own threads meanwhile.
      def reply_within(seconds)
        previous = Thread.current[:selenium_reply_limit]
        Thread.current[:selenium_reply_limit] = seconds || Float::INFINITY
        yield
      ensure
        Thread.current[:selenium_reply_limit] = previous
      end

      def send_cmd(**payload)
        # IOError to match what writing to an already-closed socket raises
        raise IOError, 'WebSocket connection is closed' if @closing

        # Callbacks send commands from their own threads, so the id must be
        # allocated and registered atomically or two commands can share one
        id = @messages_mtx.synchronize do
          next_id.tap { |new_id| pending_responses[new_id] = ConditionVariable.new }
        end

        begin
          before_send.each { |callable| callable.call(payload) }
          data = payload.merge(id: id)
          WebDriver.logger.debug('WebSocket ->', id: :ws) { data.to_s[...MAX_LOG_MESSAGE_SIZE] }
          write_frame(JSON.generate(data))
          await_response(id)
        ensure
          @messages_mtx.synchronize do
            pending_responses.delete(id)
            messages.delete(id)
          end
        end
      end

      private

      def messages
        @messages ||= {}
      end

      def pending_responses
        @pending_responses ||= {}
      end

      def write_frame(data)
        out_frame = WebSocket::Frame::Outgoing::Client.new(version: ws.version, data: data, type: 'text')
        # Listener threads send commands too, and a large frame can go out in more than one write
        @write_mtx.synchronize { socket.write(out_frame.to_s) }
      rescue *CONNECTION_ERRORS => e
        raise e, "WebSocket is closed (#{e.class}: #{e.message})"
      end

      def await_response(id)
        limit = Thread.current[:selenium_reply_limit] || RESPONSE_WAIT_TIMEOUT
        deadline = Process.clock_gettime(Process::CLOCK_MONOTONIC) + limit
        @messages_mtx.synchronize do
          until messages.key?(id)
            raise IOError, 'WebSocket connection closed while waiting for a response' if @closing

            remaining = deadline - Process.clock_gettime(Process::CLOCK_MONOTONIC)
            raise Error::TimeoutError, "timed out after #{limit} seconds" if remaining <= 0

            pending_responses[id].wait(@messages_mtx, (remaining if remaining.finite?))
          end
          messages.delete(id)
        end
      end

      # Once the socket is closed no reply can arrive, so wake waiters instead of letting them run out the timeout
      def release_pending_responses
        @messages_mtx.synchronize { pending_responses.each_value(&:broadcast) }
      end

      def process_handshake
        socket.print(ws.to_s)
        ws << socket.readpartial(1024) until ws.finished?
      end

      def attach_socket_listener
        Thread.new do
          Thread.current.report_on_exception = false

          loop do
            break if @closing

            incoming_frame << socket.readpartial(1024)

            process_incoming_frames
            break if frame_dropped?
          end
        rescue *CONNECTION_ERRORS, WebSocket::Error => e
          WebDriver.logger.debug "WebSocket listener closed: #{e.class}: #{e.message}", id: :ws
        ensure
          # Nothing reads replies once the listener stops, however it stopped
          close_socket
        end
      end

      def close_socket
        @closing_mtx.synchronize { @closing = true }
        socket.close
      rescue *CONNECTION_ERRORS => e
        WebDriver.logger.debug "WebSocket socket closed: #{e.class}: #{e.message}", id: :ws
      ensure
        release_pending_responses
        @event_receiver&.close
      end

      def process_incoming_frames
        while (frame = incoming_frame.next)
          break if @closing

          message = process_frame(frame)
          next unless message['method']

          @event_receiver&.receive(message['method'], message['params'])
          @messages_mtx.synchronize { callbacks[message['method']].dup }.each do |callback|
            @callback_threads.add(callback_thread(message['params'], &callback))
          end
        end
      end

      # True when the buffered frame could not be decoded (e.g. exceeds MAX_FRAME_SIZE).
      # websocket-ruby swallows the error and keeps returning nil, so surface it and close
      # the connection here instead of leaving a dead listener on an open socket.
      def frame_dropped?
        return false unless incoming_frame.error?

        WebDriver.logger.error("WebSocket frame dropped (#{incoming_frame.error}); if payloads can legitimately " \
                               "exceed #{WebSocket.max_frame_size} bytes, set WebSocket.max_frame_size " \
                               'to a higher value', id: :ws)
        close_socket
        true
      end

      def apply_frame_size_limit
        WebSocket.max_frame_size = MAX_FRAME_SIZE if WebSocket.max_frame_size < MAX_FRAME_SIZE
      end

      def incoming_frame
        @incoming_frame ||= WebSocket::Frame::Incoming::Client.new(version: ws.version)
      end

      def process_frame(frame)
        message = frame.to_s

        # Firefox will periodically fail on unparsable empty frame
        return {} if message.empty?

        begin
          msg = JSON.parse(message, max_nesting: MAX_JSON_NESTING)
        rescue JSON::ParserError => e
          WebDriver.logger.error("Dropped a WebSocket frame that could not be parsed (#{e.class})", id: :ws)
          WebDriver.logger.debug('WebSocket <- unparsed', id: :ws) do
            "#{e.message[...MAX_LOG_MESSAGE_SIZE].inspect} #{message[...MAX_LOG_MESSAGE_SIZE].inspect}"
          end
          return {}
        end
        if msg.key?('id')
          @messages_mtx.synchronize do
            # Replies to commands that already timed out are dropped so they don't accumulate
            if (waiter = pending_responses[msg['id']])
              messages[msg['id']] = msg
              waiter.signal
            end
          end
        end

        WebDriver.logger.debug('WebSocket <-', id: :ws) { msg.to_s[...MAX_LOG_MESSAGE_SIZE] }
        msg
      end

      def callback_thread(params)
        Thread.new do
          Thread.current.abort_on_exception = false
          Thread.current.report_on_exception = false
          ListenerErrors.listener_thread!
          next if @closing

          yield params
        rescue Error::WebDriverError, *CONNECTION_ERRORS => e
          WebDriver.logger.debug "Callback aborted: #{e.class}: #{e.message}", id: :ws
        rescue StandardError => e
          next if @closing

          bt = Array(e.backtrace).first(5).join("\n")
          WebDriver.logger.error "Callback error: #{e.class}: #{e.message}\n#{bt}", id: :ws
        end
      end

      def socket
        @socket ||= if URI(@url).scheme == 'wss'
                      socket = TCPSocket.new(ws.host, ws.port)
                      socket = OpenSSL::SSL::SSLSocket.new(socket, OpenSSL::SSL::SSLContext.new)
                      socket.sync_close = true
                      socket.connect

                      socket
                    else
                      TCPSocket.new(ws.host, ws.port)
                    end
      end

      def ws
        @ws ||= WebSocket::Handshake::Client.new(url: @url)
      end

      def next_id
        @id = (@id || 0) + 1
      end
    end # BiDi
  end # WebDriver
end # Selenium

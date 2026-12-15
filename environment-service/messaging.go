package main

import (
	"context"
	"errors"
	"log/slog"
	"net"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	amqp "github.com/rabbitmq/amqp091-go"
)

const (
	commandExchange   = "shawnlab.environment.commands"
	commandQueue      = "shawnlab.environment.service"
	deadLetter        = "shawnlab.environment.commands.dead"
	lifecycleExchange = "shawnlab.environment.lifecycle"
	backendEventQueue = "shawnlab.business.environment.lifecycle"
)

func rabbitTopology(ch *amqp.Channel) error {
	for _, exchange := range []string{commandExchange, lifecycleExchange} {
		if err := ch.ExchangeDeclare(exchange, "topic", true, false, false, false, nil); err != nil {
			return err
		}
	}
	if _, err := ch.QueueDeclare(deadLetter, true, false, false, false, nil); err != nil {
		return err
	}
	args := amqp.Table{"x-dead-letter-exchange": "", "x-dead-letter-routing-key": deadLetter}
	if _, err := ch.QueueDeclare(commandQueue, true, false, false, false, args); err != nil {
		return err
	}
	for _, key := range []string{provisionCommand, resetCommand, terminateCommand} {
		if err := ch.QueueBind(commandQueue, key, commandExchange, false, nil); err != nil {
			return err
		}
	}
	if _, err := ch.QueueDeclare(backendEventQueue, true, false, false, false, nil); err != nil {
		return err
	}
	return ch.QueueBind(backendEventQueue, "environment.#", lifecycleExchange, false, nil)
}

func dialRabbit(url string) (*amqp.Connection, error) {
	if _, err := amqp.ParseURI(url); err != nil {
		return nil, errors.New("invalid RABBITMQ_URL")
	}
	return amqp.DialConfig(url, amqp.Config{
		Heartbeat: 10 * time.Second,
		Dial:      amqp.DefaultDial(5 * time.Second),
	})
}

func rabbitLoop(ctx context.Context, url string, serve func(context.Context, *amqp.Channel) error) {
	for ctx.Err() == nil {
		err := rabbitOnce(ctx, url, serve)
		if ctx.Err() != nil {
			return
		}
		slog.Warn("RabbitMQ loop restarting", "error", sanitizedRabbitError(err))
		select {
		case <-ctx.Done():
		case <-time.After(3 * time.Second):
		}
	}
}

func sanitizedRabbitError(err error) string {
	if err == nil {
		return "connection closed"
	}
	var protocolErr *amqp.Error
	if errors.As(err, &protocolErr) {
		return protocolErr.Error()
	}
	var networkErr *net.OpError
	if errors.As(err, &networkErr) {
		return networkErr.Op + " " + networkErr.Net + " failed"
	}
	return err.Error()
}

func rabbitOnce(ctx context.Context, url string, serve func(context.Context, *amqp.Channel) error) error {
	conn, err := dialRabbit(url)
	if err != nil {
		return err
	}
	defer func() { _ = conn.CloseDeadline(time.Now().Add(time.Second)) }()
	unregister := context.AfterFunc(ctx, func() { _ = conn.CloseDeadline(time.Now().Add(time.Second)) })
	defer unregister()
	ch, err := conn.Channel()
	if err != nil {
		return err
	}
	if err := rabbitTopology(ch); err != nil {
		return err
	}
	return serve(ctx, ch)
}

func (s store) consume(ctx context.Context, ch *amqp.Channel) error {
	if err := ch.Qos(1, 0, false); err != nil {
		return err
	}
	deliveries, err := ch.ConsumeWithContext(ctx, commandQueue, "", false, false, false, false, nil)
	if err != nil {
		return err
	}
	for msg := range deliveries {
		c, hash, err := parseCommand(msg.Body, msg.RoutingKey)
		if err != nil {
			slog.Warn("invalid command sent to dead letter queue", "routingKey", msg.RoutingKey, "error", err)
			if err := msg.Reject(false); err != nil {
				return err
			}
			continue
		}
		commandCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		err = s.apply(commandCtx, c, hash)
		cancel()
		if errors.Is(err, errCommandConflict) {
			if err := msg.Reject(false); err != nil {
				return err
			}
			continue
		}
		if err != nil {
			// Closing the connection requeues the unacknowledged command.
			slog.Error("command transaction failed", "command", c.ID, "error", err)
			return errors.New("command could not be committed")
		}
		if err := msg.Ack(false); err != nil {
			return err
		}
	}
	return nil
}

func (s store) relay(ctx context.Context, ch *amqp.Channel) error {
	if err := ch.Confirm(false); err != nil {
		return err
	}
	returned := ch.NotifyReturn(make(chan amqp.Return, 1))
	for ctx.Err() == nil {
		sent, err := s.publishEvent(ctx, ch, returned)
		if err != nil {
			return err
		}
		if sent {
			continue
		}
		select {
		case <-ctx.Done():
		case <-time.After(300 * time.Millisecond):
		}
	}
	return nil
}

func (s store) publishEvent(ctx context.Context, ch *amqp.Channel, returned <-chan amqp.Return) (sent bool, err error) {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	err = s.withWorkerLock(ctx, 92154, func(conn *pgxpool.Conn) error {
		var id, key string
		var data []byte
		err := conn.QueryRow(ctx, `
			SELECT event_id::text,routing_key,payload,next_attempt_at<=clock_timestamp()
			FROM outbox_events WHERE published_at IS NULL ORDER BY created_at,event_id LIMIT 1`).
			Scan(&id, &key, &data, &sent)
		if errors.Is(err, pgx.ErrNoRows) || (err == nil && !sent) {
			return nil
		}
		if err != nil {
			return err
		}
		confirm, err := ch.PublishWithDeferredConfirm(lifecycleExchange, key, true, false, amqp.Publishing{
			MessageId: id, Type: key, ContentType: "application/json", DeliveryMode: amqp.Persistent, Body: data,
		})
		if err == nil {
			var ack bool
			ack, err = confirm.WaitContext(ctx)
			if err == nil && !ack {
				err = errors.New("lifecycle event negatively acknowledged")
			}
			select {
			case <-returned:
				err = errors.New("lifecycle event returned as unroutable")
			default:
			}
		}
		if err != nil {
			retryCtx, finish := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
			defer finish()
			_, updateErr := conn.Exec(retryCtx, `
				UPDATE outbox_events SET attempts=attempts+1,
					next_attempt_at=clock_timestamp()+make_interval(secs=>LEAST(60,power(2,LEAST(attempts,6))))
				WHERE event_id=$1::uuid`, id)
			return errors.Join(err, updateErr)
		}
		_, err = conn.Exec(ctx, `UPDATE outbox_events SET published_at=clock_timestamp() WHERE event_id=$1::uuid`, id)
		return err
	})
	return sent, err
}

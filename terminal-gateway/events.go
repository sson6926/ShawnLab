package main

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
)

type lifecycleEvent struct {
	Version     int    `json:"eventVersion"`
	Type        string `json:"eventType"`
	Environment string `json:"environmentId"`
	Generation  int64  `json:"generation"`
	Data        struct {
		Reason string `json:"reason"`
	} `json:"data"`
}

func (g *gateway) invalidate(e lifecycleEvent) {
	if e.Version != 1 || !idPattern.MatchString(e.Environment) {
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	for _, entry := range g.active {
		if entry.Environment != e.Environment {
			continue
		}
		switch e.Type {
		case "environment.ready", "environment.resetting":
			if (e.Type == "environment.ready" && entry.Generation < e.Generation) ||
				(e.Type == "environment.resetting" && entry.Generation == e.Generation) {
				entry.cancel(errors.New("ENVIRONMENT_RESET"))
			}
		case "environment.failed":
			if entry.Generation == e.Generation {
				entry.cancel(errors.New("TARGET_UNAVAILABLE"))
			}
		case "environment.terminating", "environment.terminated", "environment.expired":
			if e.Type == "environment.expired" || e.Data.Reason == "ENVIRONMENT_EXPIRED" {
				entry.cancel(errors.New("ENVIRONMENT_EXPIRED"))
			} else {
				entry.cancel(errors.New("ENVIRONMENT_TERMINATED"))
			}
		}
	}
}

func (g *gateway) events(ctx context.Context, url string) {
	const exchange = "shawnlab.environment.lifecycle"
	for ctx.Err() == nil {
		err := g.consumeEvents(ctx, url, exchange)
		if ctx.Err() != nil {
			return
		}
		slog.Warn("lifecycle subscription disconnected", "error", err)
		select {
		case <-ctx.Done():
		case <-time.After(3 * time.Second):
		}
	}
}

func (g *gateway) revalidateConnections() {
	g.mu.Lock()
	defer g.mu.Unlock()
	for _, entry := range g.active {
		select {
		case entry.wake <- struct{}{}:
		default:
		}
	}
}

func (g *gateway) consumeEvents(ctx context.Context, url, exchange string) error {
	conn, err := amqp.DialConfig(url, amqp.Config{Heartbeat: 10 * time.Second, Dial: amqp.DefaultDial(5 * time.Second)})
	if err != nil {
		return errors.New("RabbitMQ connection failed")
	}
	defer func() { _ = conn.CloseDeadline(time.Now().Add(time.Second)) }()
	stop := context.AfterFunc(ctx, func() { _ = conn.CloseDeadline(time.Now().Add(time.Second)) })
	defer stop()
	ch, err := conn.Channel()
	if err != nil {
		return err
	}
	if err := ch.ExchangeDeclare(exchange, "topic", true, false, false, false, nil); err != nil {
		return err
	}
	queue, err := ch.QueueDeclare("", false, true, true, false, nil)
	if err != nil {
		return err
	}
	if err := ch.QueueBind(queue.Name, "environment.#", exchange, false, nil); err != nil {
		return err
	}
	if err := ch.Qos(32, 0, false); err != nil {
		return err
	}
	messages, err := ch.ConsumeWithContext(ctx, queue.Name, "", false, true, false, false, nil)
	if err != nil {
		return err
	}
	defer g.revalidateConnections()
	for m := range messages {
		var e lifecycleEvent
		if len(m.Body) <= 16384 && json.Unmarshal(m.Body, &e) == nil && e.Type == m.RoutingKey {
			g.invalidate(e)
		}
		if err := m.Ack(false); err != nil {
			return err
		}
	}
	return errors.New("RabbitMQ subscription closed")
}

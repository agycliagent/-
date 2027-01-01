package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// Keep the remote tool set independent of the shell server, including when
// the local options enable su. The client cannot choose a backend or command.
func newAssistServer(o options, b *bridge) *mcp.Server {
	s := mcp.NewServer(&mcp.Implementation{Name: "android-phone-assist", Version: version}, &mcp.ServerOptions{
		Instructions: "Ask the owner before each action. Every call needs separate local approval. " +
			"Never enter credentials, approve permissions or payments, or retry uncertain actions. " +
			"Tap and swipe affect the screen visible at approval time. Confirm the target with the owner first.",
	})
	if o.local() {
		addAssistTool(s, b, "android_shell", "phone_identity", "Read the Android terminal app's Unix identity with id.", assistFixed("id"))
	} else if o.adb() {
		addAssistTool(s, b, "adb_shell", "phone_identity", "Read the selected phone's ADB shell identity with id.", assistFixed("id"))
	}
	if !o.adb() {
		return s
	}
	addAssistTool(s, b, "adb_shell", "phone_display", "Read physical and override display sizes in pixels with wm size.", assistFixed("wm size"))
	addAssistTool(s, b, "adb_shell", "phone_key", "Press Home, Back or Recents once.", assistKey)
	addAssistTool(s, b, "adb_shell", "phone_tap", "Tap once on the current screen. Coordinates are integer pixels from the top left, each 0–16383.", assistTap)
	addAssistTool(s, b, "adb_shell", "phone_swipe", "Swipe once from (x1,y1) to (x2,y2). Use integer pixels from the top left, each 0–16383, and an integer duration of 50–3000 ms.", assistSwipe)
	addAssistTool(s, b, "adb_shell", "phone_settings", "Open the main Android Settings screen without changing settings.", assistFixed("am start -a android.settings.SETTINGS -p com.android.settings"))
	return s
}

// Typed struct inputs let the SDK reject missing, unexpected and mistyped
// properties before any ADB or terminal interaction.
func addAssistTool[T any](s *mcp.Server, b *bridge, kind, name, description string, build func(T) (string, error)) {
	tool := &mcp.Tool{Name: name, Description: description}
	if name == "phone_identity" || name == "phone_display" {
		tool.Annotations = &mcp.ToolAnnotations{ReadOnlyHint: true}
	}
	mcp.AddTool(s, tool, func(ctx context.Context, _ *mcp.CallToolRequest, in T) (*mcp.CallToolResult, result, error) {
		if b == nil || b.approve == nil {
			return nil, result{}, errors.New("local approval is unavailable")
		}
		command, err := build(in)
		if err != nil {
			return nil, result{}, err
		}
		ctx, cancel := toolContext(ctx)
		defer cancel()
		if err := ctx.Err(); err != nil {
			return nil, result{}, err
		}
		r, err := b.execute(ctx, kind, commandInput{Command: command})
		if err != nil {
			return nil, result{}, err
		}
		// Android's am can report an activity resolution error with exit 0.
		if !r.failed() && !(name == "phone_settings" && (assistLaunchError(r.Stdout) || assistLaunchError(r.Stderr))) {
			return nil, r, nil
		}
		data, _ := json.Marshal(r)
		return &mcp.CallToolResult{IsError: true, StructuredContent: r, Content: []mcp.Content{&mcp.TextContent{Text: string(data)}}}, r, nil
	})
}

func assistLaunchError(output string) bool {
	for line := range strings.Lines(output) {
		line = strings.TrimSpace(line)
		if strings.HasPrefix(line, "Error:") || strings.HasPrefix(line, "Error type ") {
			return true
		}
	}
	return false
}

func assistFixed(command string) func(struct{}) (string, error) {
	return func(struct{}) (string, error) { return command, nil }
}

type assistKeyInput struct {
	Key string `json:"key" jsonschema:"One of home, back, recents."`
}

func assistKey(in assistKeyInput) (string, error) {
	switch in.Key {
	case "home":
		return "input keyevent KEYCODE_HOME", nil
	case "back":
		return "input keyevent KEYCODE_BACK", nil
	case "recents":
		return "input keyevent KEYCODE_APP_SWITCH", nil
	default:
		return "", errors.New("key must be home, back or recents")
	}
}

type assistTapInput struct {
	X int `json:"x"`
	Y int `json:"y"`
}

type assistSwipeInput struct {
	X1         int `json:"x1"`
	Y1         int `json:"y1"`
	X2         int `json:"x2"`
	Y2         int `json:"y2"`
	DurationMS int `json:"duration_ms"`
}

func assistCoordinates(coords ...int) error {
	for _, value := range coords {
		if value < 0 || value > 16383 {
			return errors.New("coordinates must be integer pixels in the range 0–16383")
		}
	}
	return nil
}

func assistTap(in assistTapInput) (string, error) {
	if err := assistCoordinates(in.X, in.Y); err != nil {
		return "", err
	}
	return fmt.Sprintf("input tap %d %d", in.X, in.Y), nil
}

func assistSwipe(in assistSwipeInput) (string, error) {
	if err := assistCoordinates(in.X1, in.Y1, in.X2, in.Y2); err != nil {
		return "", err
	}
	if in.DurationMS < 50 || in.DurationMS > 3000 {
		return "", errors.New("duration_ms must be an integer in the range 50–3000")
	}
	return fmt.Sprintf("input swipe %d %d %d %d %d", in.X1, in.Y1, in.X2, in.Y2, in.DurationMS), nil
}

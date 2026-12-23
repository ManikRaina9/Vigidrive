
import { useEffect, useRef, useState } from "react";
import "./App.css";

const API_URL = "http://127.0.0.1:8000";

function App() {
  const [isOn, setIsOn] = useState(false);
  const [mode, setMode] = useState("Automatic");
  const [cameraError, setCameraError] = useState("");
  const [cameraReady, setCameraReady] = useState(false);
  const [apiError, setApiError] = useState("");

  const videoRef = useRef(null);
  const streamRef = useRef(null);
  const canvasRef = useRef(null);
  const frameSendingRef = useRef(false);

  const radarRange =
    mode === "Highway"
      ? "HIGH"
      : mode === "Mountain"
      ? "LOW"
      : "AUTO";

  // Communicate with FastAPI
  async function apiRequest(endpoint, options = {}) {
    const response = await fetch(`${API_URL}${endpoint}`, options);

    if (!response.ok) {
      let message = `Backend error: ${response.status}`;

      try {
        const errorData = await response.json();
        message = errorData.detail || message;
      } catch {
        // Keep default error message
      }

      throw new Error(message);
    }

    return response.json();
  }

  // Check backend connection and retrieve current state
  useEffect(() => {
    async function checkBackend() {
      try {
        const data = await apiRequest("/api/status");

        setIsOn(data.is_on);
        setMode(data.mode);
        setApiError("");
      } catch (error) {
        console.error("Backend connection error:", error);
        setApiError("Backend is not connected. Start FastAPI.");
      }
    }

    checkBackend();
  }, []);

  // Update camera connection in backend
  async function updateCameraStatus(connected) {
    try {
      await apiRequest(
        `/api/camera?connected=${connected}`,
        { method: "POST" }
      );
    } catch (error) {
      console.error("Camera status update failed:", error);
    }
  }

  // Start and stop camera
  useEffect(() => {
    if (!isOn) {
      setCameraReady(false);
      setCameraError("");

      updateCameraStatus(false);

      if (streamRef.current) {
        streamRef.current.getTracks().forEach(track => track.stop());
        streamRef.current = null;
      }

      return;
    }

    let cancelled = false;
    let currentStream = null;

    async function startCamera() {
      try {
        setCameraError("");
        setCameraReady(false);

        if (!navigator.mediaDevices?.getUserMedia) {
          throw new Error("Camera API is unavailable.");
        }

        const stream = await navigator.mediaDevices.getUserMedia({
          video: true,
          audio: false
        });

        if (cancelled) {
          stream.getTracks().forEach(track => track.stop());
          return;
        }

        currentStream = stream;
        streamRef.current = stream;

        const video = videoRef.current;

        if (!video) {
          throw new Error("Video element not found.");
        }

        video.srcObject = stream;
        await video.play();

        if (!cancelled) {
          setCameraReady(true);
          updateCameraStatus(true);
        }

      } catch (error) {
        console.error("Camera Error:", error);

        if (!cancelled) {
          setCameraError(
            `${error.name || "Error"}: ${error.message}`
          );

          updateCameraStatus(false);
        }

        if (currentStream) {
          currentStream.getTracks().forEach(track => track.stop());
          currentStream = null;
          streamRef.current = null;
        }
      }
    }

    startCamera();

    return () => {
      cancelled = true;

      if (currentStream) {
        currentStream.getTracks().forEach(track => track.stop());
      }

      if (streamRef.current === currentStream) {
        streamRef.current = null;
      }

      if (videoRef.current) {
        videoRef.current.srcObject = null;
      }
    };
  }, [isOn]);

  // Capture and send camera frames to FastAPI
  useEffect(() => {
    if (!isOn || !cameraReady) {
      return;
    }

    let cancelled = false;

    async function sendCameraFrame() {
      if (frameSendingRef.current || cancelled) {
        return;
      }

      const video = videoRef.current;
      const canvas = canvasRef.current;

      if (
        !video ||
        !canvas ||
        video.readyState < 2 ||
        !video.videoWidth ||
        !video.videoHeight
      ) {
        return;
      }

      frameSendingRef.current = true;

      try {
        canvas.width = video.videoWidth;
        canvas.height = video.videoHeight;

        const context = canvas.getContext("2d");

        context.drawImage(
          video,
          0,
          0,
          canvas.width,
          canvas.height
        );

        const blob = await new Promise(resolve => {
          canvas.toBlob(resolve, "image/jpeg", 0.7);
        });

        if (!blob) {
          throw new Error("Could not capture camera frame.");
        }

        const formData = new FormData();

        formData.append("file", blob, "camera_frame.jpg");

        await apiRequest("/api/frame", {
          method: "POST",
          body: formData
        });

      } catch (error) {
        if (!cancelled) {
          console.error("Frame transmission error:", error);
        }
      } finally {
        frameSendingRef.current = false;
      }
    }

    // Send first frame immediately
    sendCameraFrame();

    // Send another frame every second
    const intervalId = setInterval(sendCameraFrame, 1000);

    return () => {
      cancelled = true;
      clearInterval(intervalId);
    };
  }, [isOn, cameraReady]);

  // ON/OFF control connected to backend
  const toggleSystem = async () => {
    const newState = !isOn;

    try {
      const data = await apiRequest("/api/system", {
        method: "POST",
        headers: {
          "Content-Type": "application/json"
        },
        body: JSON.stringify({
          is_on: newState
        })
      });

      setIsOn(newState);
      setApiError("");

      console.log("System updated:", data);

    } catch (error) {
      console.error(error);
      setApiError("Could not update system. Check backend.");
    }
  };

  // Driving mode selection connected to backend
  const changeMode = async (selectedMode) => {
    try {
      const data = await apiRequest("/api/mode", {
        method: "POST",
        headers: {
          "Content-Type": "application/json"
        },
        body: JSON.stringify({
          mode: selectedMode
        })
      });

      setMode(data.mode);
      setApiError("");

      console.log("Mode updated:", data);

    } catch (error) {
      console.error(error);
      setApiError("Could not change mode. Check backend.");
    }
  };

  const handleBack = () => {
    window.history.back();
  };

  const modes = [
    {
      name: "Highway",
      icon: "🛣️",
      description: "Long radar range"
    },
    {
      name: "Automatic",
      icon: "🔄",
      description: "Adaptive radar range"
    },
    {
      name: "Mountain",
      icon: "⛰️",
      description: "Short radar range"
    }
  ];

  return (
    <div className="app">

      {/* Header */}
      <header className="topbar">

        <button className="back-button" onClick={handleBack}>
          <span>←</span> Back
        </button>

        <div className="brand">
          <span className="brand-icon">🛡️</span>
          <h1>Vigi<span>Drive</span></h1>
        </div>

        <button
          className={`power-button ${isOn ? "active" : ""}`}
          onClick={toggleSystem}
        >
          {isOn ? "ON" : "OFF"}
          <span className="power-circle"></span>
        </button>

      </header>

      <main className="main-content">

        {/* Camera */}
        <section className="camera-section">

          <div className="camera-header">
            <span className={`live-dot ${cameraReady ? "live" : ""}`}></span>
            {cameraReady
              ? "LIVE CAMERA FEED"
              : isOn
              ? "CONNECTING CAMERA"
              : "CAMERA STANDBY"}
          </div>

          <div className="camera-screen">

            {isOn && (
              <video
                ref={videoRef}
                autoPlay
                playsInline
                muted
                className="camera-video"
                style={{
                  display: cameraReady ? "block" : "none"
                }}
              />
            )}

            {(!isOn || !cameraReady) && (
              <div className="camera-placeholder">

                <div className="camera-icon">📷</div>

                <h2>
                  {!isOn
                    ? "Camera is Off"
                    : cameraError
                    ? "Camera Error"
                    : "Connecting Camera..."}
                </h2>

                <p>
                  {!isOn
                    ? "Switch ON VigiDrive to activate the camera"
                    : cameraError || "Waiting for camera connection"}
                </p>

              </div>
            )}

          </div>

          <div className="camera-footer">
            <span className={`status-dot ${cameraReady ? "green" : ""}`}></span>
            {cameraReady ? "Camera Active" : "Camera Inactive"}
          </div>

          {/* Hidden canvas used to capture frames */}
          <canvas
            ref={canvasRef}
            style={{ display: "none" }}
          />

        </section>

        {/* Driving Modes */}
        <section className="controls-section">

          <h2>Driving Modes</h2>

          <p className="section-subtitle">
            Select your driving environment
          </p>

          <div className="mode-list">

            {modes.map(item => (
              <button
                key={item.name}
                className={`mode-card ${
                  mode === item.name ? "selected" : ""
                }`}
                onClick={() => changeMode(item.name)}
              >

                <span className="mode-icon">
                  {item.icon}
                </span>

                <span className="mode-info">
                  <strong>{item.name} Mode</strong>
                  <small>{item.description}</small>
                </span>

                <span className="mode-check">
                  {mode === item.name ? "✓" : ""}
                </span>

              </button>
            ))}

          </div>

          {/* Radar Status */}
          <div className="radar-card">

            <div className="radar-heading">
              <span>📡</span>
              <strong>Radar Status</strong>
            </div>

            <div className="radar-range">
              <span>Detection Range</span>

              <strong
                className={
                  radarRange === "HIGH"
                    ? "high-range"
                    : radarRange === "LOW"
                    ? "low-range"
                    : "auto-range"
                }
              >
                {radarRange}
              </strong>
            </div>

            <p className="radar-description">
              {mode === "Highway"
                ? "Long-range radar selected."
                : mode === "Mountain"
                ? "Short-range radar selected."
                : "Automatic range selection will be enabled after model integration."}
            </p>

          </div>

          {/* Backend Error */}
          {apiError && (
            <p style={{ color: "#f87171", fontSize: "13px" }}>
              {apiError}
            </p>
          )}

        </section>

      </main>

      <footer className="footer">
        VigiDrive © 2026 | Visibility-Aware Driving Assistance
      </footer>

    </div>
  );
}

export default App;

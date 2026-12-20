import { RtcSession } from "@/services/rtc-common";
import { applyPreferredVideoCodecs, injectAudioOpusSdp } from "@/services/sdp";
import type { IceServerConfig, SignalingEnvelope, TransportMode } from "@/types/cast";

interface ReceiverMediaCallbacks {
  sendSignal: (msg: SignalingEnvelope) => void;
  onStream: (stream: MediaStream | null) => void;
  onTransportChange: (mode: TransportMode) => void;
  onError: (message: string) => void;
}

// 接收端媒体引擎：基于单 WebRTC 连接接收 STUN/TURN 流
export class CastReceiverMedia {
  private readonly callbacks: ReceiverMediaCallbacks;
  private readonly rtc: RtcSession;
  private remoteStream: MediaStream | null = null;
  private streamPublished = false;

  constructor(callbacks: ReceiverMediaCallbacks) {
    this.callbacks = callbacks;
    this.rtc = new RtcSession("answerer", {
      sendSignal: callbacks.sendSignal,
      onTransportChange: callbacks.onTransportChange,
      onError: callbacks.onError,
      onTrack: (event) => {
        const stream = this.remoteStream ?? new MediaStream();
        this.remoteStream = stream;
        if (!stream.getTracks().some((t) => t.id === event.track.id)) {
          stream.addTrack(event.track);
        }
        event.track.onended = () => {
          stream.removeTrack(event.track);
        };
        if (!this.streamPublished) {
          this.streamPublished = true;
          this.callbacks.onStream(stream);
        }
      },
    });
  }

  startSession(sessionId: string, iceServers: IceServerConfig[]): void {
    this.stop();
    this.remoteStream = new MediaStream();
    this.streamPublished = false;
    this.rtc.open({ sessionId, iceServers });
  }

  async handleOffer(sessionId: string, sdp: RTCSessionDescriptionInit): Promise<void> {
    const pc = this.rtc.peerConnection;
    if (!pc || !this.rtc.isActiveFor(sessionId)) return;
    try {
      const applied = await this.rtc.setRemoteDescription(sessionId, sdp);
      if (!applied) return;
      applyPreferredVideoCodecs(pc, "receiver");
      const answer = await pc.createAnswer();
      const tunedAnswer: RTCSessionDescriptionInit = answer.sdp
        ? { ...answer, sdp: injectAudioOpusSdp(answer.sdp) }
        : answer;
      try {
        await pc.setLocalDescription(tunedAnswer);
      } catch {
        await pc.setLocalDescription(answer);
      }
      this.callbacks.sendSignal({
        type: "signal:answer",
        session_id: sessionId,
        sdp: pc.localDescription?.toJSON() ?? answer,
      });
    } catch {
      this.rtc.handleRecovery("响应媒体协商失败");
    }
  }

  async handleCandidate(
    sessionId: string,
    candidate: RTCIceCandidateInit,
  ): Promise<void> {
    await this.rtc.addCandidate(sessionId, candidate);
  }

  stop(): void {
    this.rtc.close();
    this.remoteStream = null;
    this.streamPublished = false;
    this.callbacks.onStream(null);
    this.callbacks.onTransportChange("idle");
  }

  async getStats(): Promise<RTCStatsReport | null> {
    return this.rtc.getStats();
  }
}

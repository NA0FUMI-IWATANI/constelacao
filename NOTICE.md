# Avisos de terceiros — Constelação

O Constelação é distribuído sob a **GNU General Public License v3.0**
(ver `LICENSE`). Componentes de terceiros embutidos no APK, com suas
licenças:

| Componente | Uso | Licença |
|---|---|---|
| [llama.cpp / ggml](https://github.com/ggml-org/llama.cpp) v1.2.0 | motor de conversa + RPC entre aparelhos | MIT |
| [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) `baf7eda` | geração de imagem local | MIT |
| [whatsmeow](https://github.com/tulir/whatsmeow) (pinado em `whatsapp/go.mod`) | conector WhatsApp | MPL-2.0 |
| `go.mau.fi/libsignal` (dependência do whatsmeow) | criptografia do protocolo | **GPL-3.0** |
| `go.mau.fi/util` (dependência do whatsmeow) | utilidades | MPL-2.0 |
| `mattn/go-sqlite3` | sessão do WhatsApp | MIT |
| `skip2/go-qrcode` | QR de pareamento | MIT |
| Demais dependências Go indiretas | — | versões e licenças nos módulos pinados em `whatsapp/go.mod`/`go.sum` |
| [MOSS-TTS-Nano](https://github.com/OpenMOSS/MOSS-TTS-Nano) (modelos ONNX pinados por SHA-256 em `tools/preparar_voz.py`, quantizados) | voz falada offline embutida (voz Adam) | Apache-2.0 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) 1.20.0 (AAR Android pinado por SHA-256 no `build.sh`) | motor da voz falada | MIT |
| [federated-inference](https://github.com/erik4444/federated-inference) | inspiração do desenho; **nenhum código copiado** | MIT |

Como o binário do motor WhatsApp inclui código GPL-3.0 (libsignal), o
APK como um todo é distribuído sob GPL-3.0. O código-fonte
correspondente é este repositório mais os fontes pinados acima,
baixados pelo `build.sh` nas versões exatas.

WhatsApp é marca da Meta; este projeto não é afiliado nem endossado
pela Meta. O conector usa protocolo não oficial — use por sua conta e
risco.

Mascote: arte fornecida pelo autor do projeto.

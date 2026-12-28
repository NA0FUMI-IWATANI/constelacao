# Constelação — cluster de celulares para IA local

Um app Android só, dois modos: **Trabalhador** (empresta o aparelho) e
**Coordenador** (carrega o modelo GGUF e divide as camadas entre os
trabalhadores). Junte dois ou mais celulares da gaveta e rode um modelo
de linguagem maior do que caberia em um aparelho só — 100% local, sem
conta, sem nuvem.

| Coordenador | Chat | Chat com voz | Interface web |
|---|---|---|---|
| <img src="docs/previas/coordenador.png" width="200" alt="Coordenador com trabalhador pareado"> | <img src="docs/previas/chat.png" width="200" alt="Aba Chat"> | <img src="docs/previas/chat-voz.png" width="200" alt="Chat com resposta e botão Ouvir da voz offline"> | <img src="docs/previas/interface-web.png" width="200" alt="Interface web de chat no navegador"> |
| Trabalhador pareado, modelo GGUF e interface web | Conversa com o modelo do cluster, com anexos pelo botão + | Resposta com botão **Ouvir**: voz falada 100% offline embutida no app, sem baixar nada depois (0.8.0) | Chat no navegador, sem instalar nada |

| Menu lateral | Conectores | Ajustes |
|---|---|---|
| <img src="docs/previas/menu-lateral.png" width="200" alt="Menu lateral de navegação"> | <img src="docs/previas/conectores.png" width="200" alt="Seção Conectores"> | <img src="docs/previas/ajustes.png" width="200" alt="Ajustes de desempenho e bateria"> |
| Seções do app: Chat, Coordenador, Trabalhador, Imagem, Conectores, Ajustes e Diagnóstico | WhatsApp opcional, ferramentas locais e servidores MCP, com aprovação | Threads, GPU Vulkan, NPU honesta e liberação de bateria |

*(Capturas reais do app em uso. Endereços e código de pareamento foram
cobertos na captura do Coordenador; as capturas da interface web e do
chat com voz vão como enviadas pelo autor. A captura do menu lateral é
da 0.7.4-teste; o layout é o mesmo na versão atual.)*

> **Estado: beta de teste (0.8.0-teste).** Projeto pessoal, testado em
> poucos aparelhos. Use por sua conta e risco.

## Como funciona

- O **Coordenador** carrega um modelo **GGUF** (você escolhe o arquivo)
  e reparte as camadas entre ele e os trabalhadores via
  [llama.cpp](https://github.com/ggml-org/llama.cpp) RPC.
- Cada **Trabalhador** empresta memória e processamento. O modelo só
  precisa estar no coordenador — os outros aparelhos só precisam do
  Constelação instalado.
- Sem limite fixo de aparelhos: cada trabalhador pareado entra na
  lista. Mais aparelhos = modelo maior cabendo, não necessariamente
  mais velocidade (o Wi-Fi vira o gargalo).
- Conversa na **aba Chat** do app ou pela **interface web** que o
  coordenador serve na rede de casa (`http://IP-DO-COORDENADOR:8081`,
  protegida por chave), com anexos (foto, vídeo, documentos). Também
  expõe API compatível com OpenAI em `:8080/v1`, protegida por chave.
- **Aba Imagem**: geração de imagem local com
  [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp)
  embutido, rodando inteira no coordenador.
- **Voz falada offline embutida**: botão **Ouvir** em cada resposta
  do Chat (app e interface web) e opção "Falar respostas
  automaticamente" nos Ajustes. Motor
  [MOSS-TTS-Nano](https://github.com/OpenMOSS/MOSS-TTS-Nano)
  quantizado rodando no ONNX Runtime dentro do app, voz Adam,
  normalização pt-BR própria — sem baixar nada depois. Isso deixa
  o APK bem maior (~228 MiB) e usa ~182 MB a mais em disco na
  primeira utilização (extração dos modelos).
- **Conectores**: ferramentas locais (busca web sem chave, calculadora,
  data/hora, leitura de documento anexado) e servidores **MCP** da
  rede local, sempre com cartão de aprovação antes de executar.
  Conector **WhatsApp** opcional (ver avisos abaixo).
- **Ajustes**: threads/núcleos, GPU Vulkan (com queda automática para
  CPU), liberação da otimização de bateria. NPU não é suportada nesta
  versão do motor — o app diz isso em vez de prometer.

## Plataformas

- **Android 8.0+ (API 26+)**, só **arm64** (64 bits).
- GPU Vulkan 1.2+ para aceleração; sem isso roda em CPU.
- Sem root. Serviço em primeiro plano + wake lock para o Android não
  matar o processo (libere a otimização de bateria nos Ajustes para
  uso contínuo).

## Como usar

1. Instale o APK em todos os aparelhos (release deste repositório).
2. Nos aparelhos que vão ajudar: menu → **Trabalhador** → **Ligar
   trabalhador**. Anote o código de 6 dígitos.
3. No aparelho principal: **Coordenador** → ele encontra os
   trabalhadores na rede de casa sozinho → digite o código →
   **Parear**.
   - **Sem código (opcional)**: no trabalhador, desligue *"Exigir
     código para parear"* e o coordenador pareia direto, como o PIN
     opcional do Luar + Eclipse. Nasce ligado por segurança — sem
     código, qualquer aparelho na sua rede de casa (ou na sua rede
     Tailscale) pode usar o trabalhador.
4. **Escolher modelo GGUF** → **Iniciar cluster** → converse na aba
   **Chat**. Sem modelo, o cluster sobe mesmo assim e a interface web
   fica no ar.
5. **Fora de casa (Tailscale)**: Tailscale ligado nos dois aparelhos e
   pareamento pelo **IP manual** usando o endereço Tailscale (100.x)
   do trabalhador, mostrado na tela dele. A descoberta automática só
   funciona dentro de casa. Em casa, a conexão sai pelo Wi-Fi mesmo
   com DNS privado (ex.: AdGuard) ligado.

## Limites honestos e segurança

- **Só rede de casa ou sua rede Tailscale. Nunca exponha as portas**
  (8080, 8081, 18765–18767) para a internet. O RPC do llama.cpp não
  tem autenticação própria; as mitigações são o pareamento (código,
  salvo se você desligar), a chave da API/web e desligar tudo ao
  parar.
- Dividir o modelo **não é sinônimo de mais rápido**: o ganho é caber
  modelo maior. Bateria e calor pedem tomada e olho na temperatura.
- **WhatsApp**: conector opcional via protocolo não oficial
  (whatsmeow). Pode parar de funcionar se o WhatsApp mudar o
  protocolo e há risco de restrição do número, sobretudo no bot
  automático — que nasce desligado e é opt-in explícito, com registro
  do que respondeu. A sessão fica só no aparelho, cifrada em repouso.
  Considere um número separado.
- Modelos GGUF e de imagem são seus: baixe de fontes confiáveis e
  confira a licença de cada modelo.
- Assinatura do APK da release: chave de teste (debug). Confira o
  SHA-256 publicado na release.

## Compilar do fonte

Pré-requisitos: JDK 17, Android SDK (compileSdk 36), **NDK 28**,
CMake + Ninja, Go 1.26 (baixado pelo script se faltar) e Gradle 8+.

```bash
export ANDROID_NDK_HOME=/caminho/do/ndk/28.x
./build.sh
```

O script baixa e compila os motores nativos pinados (llama.cpp
v1.2.0, stable-diffusion.cpp commit `baf7eda`, whatsmeow via
`whatsapp/go.mod`), prepara a voz falada embutida (ONNX Runtime
1.20.0 pinado por SHA-256 e `tools/preparar_voz.py` baixando os
modelos do MOSS-TTS-Nano do Hugging Face pinados por SHA-256 e
quantizando para `app/src/main/assets/voz` — pede python3 com
venv; o script cria `native/voz-venv` com onnx + numpy), coloca os
binários em `app/src/main/jniLibs/` e gera `Constelacao-teste.apk`
na raiz. A primeira compilação demora e baixa alguns GB de
fonte/toolchain/modelos.

## Licença e créditos

**GPL-3.0** (ver `LICENSE`). O motor WhatsApp embute o `libsignal`
(GPL-3.0), então o conjunto é distribuído sob GPL-3.0 — compatível
com as licenças dos demais componentes:

- [llama.cpp / ggml](https://github.com/ggml-org/llama.cpp) — MIT
- [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) — MIT
- [whatsmeow](https://github.com/tulir/whatsmeow) — MPL-2.0
  (+ `mattn/go-sqlite3` MIT, `skip2/go-qrcode` MIT e dependências
  indiretas pinadas em `whatsapp/go.mod`)
- [MOSS-TTS-Nano](https://github.com/OpenMOSS/MOSS-TTS-Nano) —
  Apache-2.0; modelos ONNX quantizados embutidos para a voz falada
  offline (só a voz Adam).
- [ONNX Runtime](https://github.com/microsoft/onnxruntime) — MIT;
  AAR Android 1.20.0 pinado, só jar + `.so` arm64 no APK.
- [federated-inference](https://github.com/erik4444/federated-inference)
  — MIT; nenhum código copiado, o desenho coordenador + trabalhadores
  via llama.cpp RPC foi inspirado nele e reimplementado aqui.
- Mascote: arte fornecida pelo autor do projeto.

Detalhes de terceiros em `NOTICE.md`.

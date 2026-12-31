# Muse Clipador

Mapeador de teclado e mouse para jogos mobile, nativo em Kotlin, **sem ROOT**
(Android 7.0+). Inspirado nos mapeadores comerciais (estilo GG Mouse Pro):
analógico WASD, câmera no mouse, botão de tiro, macros e perfis por jogo.

## Como funciona

Dois motores de injeção, o app escolhe o melhor disponível:

1. **Acessibilidade** (sem ativação): o serviço lê o teclado físico
   (`flagRequestFilterKeyEvents`) e injeta toques com `dispatchGesture`,
   todos os dedos num único gesto continuado por tick — analógico + câmera +
   tiro simultâneos sem um cancelar o outro.
2. **Servidor ADB** (ativação com fio OTG ou depuração sem fio, sem ROOT):
   um processo `app_process` como usuário *shell* lê teclado/mouse de
   `/dev/input` e injeta `MotionEvent`s multitouch reais de touchscreen.
   É o caminho de menor latência e o que faz a câmera seguir o mouse
   dentro do jogo. Dura até reiniciar o aparelho.

## Recursos

- Tela inicial: **Iniciar Jogo**, **Adicionar Jogo**, **Conta**,
  **Sorteio/Loteria**, **Configurações**, **Ativação** e **Tutorial**
- Bolinha flutuante dentro do jogo com menu rápido (suspender/digitar,
  editar keymap, configurações, parar)
- Editor flutuante **sobre o jogo**: fundo transparente, você vê o HUD do
  jogo atrás e arrasta cada botão do mapeador pra cima do botão do jogo,
  com Salvar e Ativar direto de lá
- Ativação pelo **Shizuku**, além de cabo OTG e depuração sem fio
- Editor visual de keymap (arrastar e soltar), componentes:
  Toque, Analógico, Mira/Câmera, Macro, Botão de tiro, Suspender/Digitar
- Perfis por jogo (Free Fire e PUBG Mobile pré-configurados),
  importar/exportar keymap em JSON, transparência dos botões
- Mouse: sensibilidade normal e com mira (ADS), polling rate 30–240 Hz,
  compensação de recuo, velocidade do scroll, inverter X/Y
- Macros: **Key Down**, **Key Up**, **Loop** e **Down/Up**, com espera e
  duração de cada ação ajustáveis
- Digitação normal (suspende o mapeamento pra conversar no chat do jogo),
  atraso de comandos configurável, mostrar/ocultar bolinha e componentes

## Anti-bug (câmera / analógico / tiro)

- Um único thread de tick monta todos os dedos ativos num frame só;
  nunca há gestos concorrentes disputando.
- Cada dedo mantém o mesmo pointer id enquanto pressionado.
- Câmera recentraliza levantando e pousando o dedo no centro, sem
  arrastar de volta (sem giro invertido), e o delta do mouse é limitado
  para picos não virarem giros de 360°.
- Suspender/parar sempre solta todos os dedos (watchdog), nenhum toque
  fica preso na tela.

## Build

O APK é gerado pelo GitHub Actions (`.github/workflows/build.yml`):
compila o servidor de ativação (`server/`) para `server.dex`, embute nos
assets e roda `gradle assembleDebug`. Baixe o artefato
**muse-clipador-apk** na aba Actions.

Localmente: JDK 17 + Android SDK 34 + Gradle 8.9 → `gradle assembleDebug`
(sem o `server.dex` o app funciona só pelo motor de acessibilidade).

## Ativação (opcional, recomendada pro mouse)

Veja a tela **Ativação** dentro do app: comandos prontos para copiar,
método com fio (OTG/cabo), sem fio (depuração sem fio) e transferência
de keymaps entre dispositivos.

## Limitações honestas

- Conta e sorteio são **locais** (sem servidor próprio, sem dinheiro real).
- Sem ativação ADB, o movimento do mouse dentro do jogo é limitado pelo
  Android (o jogo recebe o mouse); teclado → toques funciona normalmente.
- Jogos podem detectar mapeadores; use por sua conta e risco.

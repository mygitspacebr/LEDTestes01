# LED Testes 01

App Android de teste para controlar um pisca/fita LED Bluetooth compatível com o app MR Star, sem usar o aplicativo oficial.

## O que esta versão testa

- Busca Bluetooth LE e lista os aparelhos encontrados, destacando nomes como `GATT--DEMO` e `MRSTAR`.
- Conexão direta, sem PIN nem senha.
- Registro dos serviços e características Bluetooth encontrados.
- Comandos `BC ... 55`: ligar, desligar, cor, brilho, velocidade, direção, alguns efeitos internos e quantidade de LEDs.
- Registro na tela para diagnóstico, com botão para compartilhar.

## Como testar

1. Feche o MR Star ou desconecte a fita dele, pois o controlador aceita uma conexão por vez.
2. Ligue a fita na tomada/USB e deixe o celular perto dela.
3. Abra o LED Testes e permita o Bluetooth. No Android 11, a localização também precisa estar ligada para a busca BLE funcionar.
4. Toque em **Procurar fita** e depois no aparelho provável, geralmente `GATT--DEMO`.
5. Quando aparecer **Conectado**, teste **Ligar**, uma cor e **Desligar**.

## Compilação

A compilação é feita pelo GitHub Actions com o workflow `.github/workflows/build-apk.yml`. O APK fica em **Actions → execução mais recente → Artifacts → app-debug-apk**.

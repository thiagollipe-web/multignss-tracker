package com.thigas.multignss.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

// Mesmo conteúdo de docs/politica-de-privacidade.html (a página pública exigida pela Play): mude os dois juntos.
private const val POLICY = """O MultiGNSS Tracker não tem cadastro, anúncios nem estatísticas de uso. O desenvolvedor não recebe nem guarda seus dados.

NO APARELHO
Posição, satélites, trilhas e mapas baixados ficam só no seu celular, assim como os alertas que você marca. "Limpar" apaga a trilha, "Apagar meus alertas" apaga os alertas; desinstalar apaga tudo. Um GPX exportado fica onde você salvar.

O QUE SAI DO APARELHO
Só quando você usa a função, por conexão criptografada:
• Rota: sua posição e o destino vão para routing.openstreetmap.de. Durante a navegação, sair da rota gera um novo pedido.
• Busca: o texto digitado e a sua região aproximada (nunca a posição exata) vão para nominatim.openstreetmap.org.
• Radares, lombadas, pedágios e limites: pontos da rota vão para servidores Overpass (overpass-api.de, overpass.kumi.systems ou overpass.private.coffee).
• Mapas: a área que você vê é pedida ao OpenStreetMap ou ao OpenTopoMap.
Esses serviços também veem o seu endereço IP e seguem as próprias políticas.

SEGUNDO PLANO
A localização continua com a tela apagada só enquanto você grava uma trilha ou navega, com notificação visível e botão "Parar".

SUAS ESCOLHAS
Você pode negar a localização nos ajustes do Android ou ligar o "Somente offline" para o mapa não usar a internet.

CONTATO
Use o e-mail do desenvolvedor na página do app na Play Store."""

@Composable
fun PrivacyLink() {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("Política de privacidade") }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Fechar") } },
        title = { Text("Política de privacidade") },
        text = { Text(POLICY, Modifier.verticalScroll(rememberScrollState())) },
    )
}

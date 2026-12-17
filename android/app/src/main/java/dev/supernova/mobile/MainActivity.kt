package dev.supernova.mobile

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp

private const val PREFS_NAME = "supernova_preferences"
private const val PREF_NICKNAME = "nickname"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        setContent {
            SuperNovaTheme {
                var nickname by remember {
                    mutableStateOf(preferences.getString(PREF_NICKNAME, "") ?: "")
                }
                var savedMessage by remember { mutableStateOf("Nickname is stored only on this device.") }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF101019),
                ) {
                    HomeScreen(
                        nickname = nickname,
                        onNicknameChange = { nickname = it.take(32) },
                        savedMessage = savedMessage,
                        onSaveNickname = {
                            val clean = nickname.trim()
                            if (clean.isBlank() || clean.any { it.isISOControl() }) {
                                savedMessage = "Enter a nickname (1–32 visible characters)."
                            } else {
                                preferences.edit().putString(PREF_NICKNAME, clean).apply()
                                nickname = clean
                                savedMessage = "Nickname saved: @$clean"
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SuperNovaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = androidx.compose.material3.darkColorScheme(
            primary = Color(0xFFB69CFF),
            secondary = Color(0xFF79D4C5),
            background = Color(0xFF101019),
            surface = Color(0xFF1B1B29),
        ),
        content = content,
    )
}

@Composable
private fun HomeScreen(
    nickname: String,
    onNicknameChange: (String) -> Unit,
    savedMessage: String,
    onSaveNickname: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "SuperNova",
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Bold,
            color = Color(0xFFF5F2FF),
        )
        Text(
            text = "LOCAL · ENCRYPTED · NO INTERNET",
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFFAAA5BC),
        )
        Spacer(Modifier.height(32.dp))

        OutlinedTextField(
            value = nickname,
            onValueChange = onNicknameChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Your nickname") },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
        )
        TextButton(onClick = onSaveNickname) {
            Text("Save nickname")
        }
        Text(
            text = savedMessage,
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFFAAA5BC),
        )
        Spacer(Modifier.height(24.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1B1B29)),
            shape = RoundedCornerShape(20.dp),
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = { },
                    enabled = false,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(disabledContainerColor = Color(0xFF3A3152)),
                ) {
                    androidx.compose.material3.Icon(Icons.Default.WifiTethering, contentDescription = null)
                    Text("  Create room")
                }
                Button(
                    onClick = { },
                    enabled = false,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    androidx.compose.material3.Icon(Icons.Default.Search, contentDescription = null)
                    Text("  Join room")
                }
                Text(
                    text = "Network controls will be enabled after the Rust engine is connected to Android.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFAAA5BC),
                )
            }
        }
        Spacer(Modifier.height(20.dp))
        androidx.compose.material3.Icon(
            imageVector = Icons.Default.Lock,
            contentDescription = "Local encrypted chat",
            tint = Color(0xFF79D4C5),
        )
        Text(
            text = "No account · No cloud server · Wi-Fi hotspot only",
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFFAAA5BC),
        )
    }
}

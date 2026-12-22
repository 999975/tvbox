package com.tvbox.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation

@Composable
internal fun VideoTogetherDialog(
    roomName: String,
    password: String,
    connected: Boolean,
    status: String,
    memberCount: Int,
    onRoomNameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onCreate: () -> Unit,
    onJoin: () -> Unit,
    onLeave: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("VideoTogether 一起看") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(status)
                if (connected) {
                    Text("当前房间人数：${memberCount.coerceAtLeast(0)} 人")
                }
                OutlinedTextField(
                    value = roomName,
                    onValueChange = onRoomNameChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("房间名称") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = onPasswordChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("房间密码（可留空）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
            }
        },
        confirmButton = {
            if (connected) {
                Button(onClick = onLeave) { Text("退出房间") }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = onCreate, enabled = roomName.isNotBlank()) {
                        Text("创建房间（房主）")
                    }
                    Button(onClick = onJoin, enabled = roomName.isNotBlank()) {
                        Text("加入房间（成员）")
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

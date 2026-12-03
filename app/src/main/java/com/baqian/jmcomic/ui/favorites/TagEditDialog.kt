package com.baqian.jmcomic.ui.favorites

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 管理标签弹窗（长按卡片 → 管理标签）。
 *
 * 一块干三件事：
 *  1. 勾选/取消该本的标签（当前标签以可删除的 chip 呈现，点 × 即删）；
 *  2. 输入新增自定义标签（source="custom"）；
 *  3. 从「本机出现过的其它标签」里快速添加，省得同一批标签反复手打。
 *
 * 状态全部在调用方（页面）手里：每次增删都回调再落库，弹窗只做展示 + 输入，
 * 避免“弹窗里改了、关掉却没保存”的不一致。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagEditDialog(
    comicName: String,
    tags: List<String>,
    suggestions: List<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val quick = remember(tags, suggestions) {
        suggestions.filter { it !in tags }.distinct().take(24)
    }
    fun submit() {
        val t = input.trim()
        if (t.isNotEmpty()) {
            onAdd(t)
            input = ""
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("管理标签", fontSize = 16.sp)
                Text(
                    comicName,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text("当前标签", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                if (tags.isEmpty()) {
                    Text("（暂无标签）", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        tags.forEach { tag ->
                            InputChip(
                                selected = true,
                                onClick = { onRemove(tag) },
                                label = { Text(tag, fontSize = 12.sp) },
                                trailingIcon = {
                                    Icon(Icons.Filled.Close, "删除标签 $tag", modifier = Modifier.size(14.dp))
                                },
                                modifier = Modifier.height(30.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("新增自定义标签") },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = { submit() }) {
                            Icon(Icons.Filled.Add, "添加")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                if (quick.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text("常用标签", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        quick.forEach { t ->
                            SuggestionChip(
                                onClick = { onAdd(t) },
                                label = { Text(t, fontSize = 12.sp) },
                                modifier = Modifier.height(28.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { submit(); onDismiss() }) { Text("完成") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

function Apply-WindowsWebUiOverlay {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)][string]$WebIndexPath,
        [Parameter(Mandatory = $true)][string]$HistorySkillPath
    )

    $html = [IO.File]::ReadAllText($WebIndexPath, [Text.Encoding]::UTF8)
    $insertionMarker = "      const calls = canUseTools ? normalizeToolCalls(msg) : [];"
    if (-not $html.Contains($insertionMarker)) {
        throw 'Windows WebUI tool-loop insertion point changed; review the packaged source before continuing.'
    }

    $toolLoop = @'
      const runWindowsToolLoop = async (firstCalls, firstMsg) => {
        let pendingCalls = firstCalls;
        let assistantMsg = firstMsg;
        let requestMessages = activeMessages.slice();
        const maxToolRounds = 6;
        for (let round = 0; pendingCalls.length && round < maxToolRounds; round++) {
          pendingCalls.forEach((call, index) => {
            if (!call.id) call.id = `tool_local_${Date.now()}_${round}_${index}`;
          });
          clearTimeout(stallTimer);
          const results = await Promise.all(pendingCalls.map(call => runToolCall(call, ui)));
          appendToolPanels(ui, pendingCalls, results);
          toolLog = (toolLog || []).concat(pendingCalls.map((call, index) => ({
            name: call?.function?.name || call?.name || 'tool',
            arguments: parseToolArgs(call),
            result: String(results[index] ?? '').slice(0, 20000)
          })));
          if (activeExchange?.ui === ui) activeExchange.toolLog = toolLog;
          armStall();

          const assistantContent = String(assistantMsg.content || '')
            .replace(/<tool_call>[\s\S]*?<\/tool_call>/gi, '').trim();
          requestMessages = requestMessages.concat([
            {role:'assistant', content:assistantContent, tool_calls:pendingCalls},
            ...pendingCalls.map((call, index) => ({
              role:'tool', tool_call_id:call.id, name:call?.function?.name || call?.name,
              content:String(results[index] ?? '')
            })),
            {role:'user', content:'请围绕用户最初的问题，依据上面的工具结果继续处理。只有确实需要更多证据时才再次调用合适的工具；工具调用必须作为可执行的 tool_calls，或使用可解析的 <tool_call> 标记，不要把工具参数 JSON 当作普通答案展示。没有其他工具需要调用后，再给出完整回答。历史问题使用现代白话，按“背景—详细回答—总结”组织；详细回答中附一条简短、逐字的史料原文及《书名·篇章》，文言只用于原文引用。'}
          ]);
          showThinking(ui, true);
          const response = await doRequest(requestMessages, {stream:$('stream').checked});
          assistantMsg = {};
          let roundAnswer = '', roundThink = '';
          if (!body.stream) {
            const payload = await response.json();
            if (payload.error) throw new Error(payload.error.message || JSON.stringify(payload));
            assistantMsg = payload.choices?.[0]?.message || {};
            usage = payload.usage || usage;
            timings = payload.timings || payload.usage?.timings || timings;
            roundAnswer = String(assistantMsg.content || '');
            roundThink = String(assistantMsg.reasoning_content || '');
            answer += roundAnswer;
            think += roundThink;
          } else {
            const reader = response.body.getReader(), decoder = new TextDecoder();
            let buffer = '', streamedCalls = [];
            const acceptEvent = line => {
              if (!line.startsWith('data:')) return;
              const data = line.slice(5).trim();
              if (!data || data === '[DONE]') return;
              let payload;
              try { payload = JSON.parse(data); } catch { return; }
              if (payload.error) throw new Error(payload.error.message || JSON.stringify(payload));
              if (payload.usage) usage = payload.usage;
              if (payload.timings) timings = payload.timings;
              const delta = payload.choices?.[0]?.delta;
              if (!delta) return;
              if (Array.isArray(delta.tool_calls)) for (const part of delta.tool_calls) {
                const index = part.index ?? 0;
                const call = streamedCalls[index] || (streamedCalls[index] = {
                  id:'', type:'function', function:{name:'', arguments:''}
                });
                if (part.id) call.id = part.id;
                if (part.function?.name) call.function.name = part.function.name;
                if (part.function?.arguments != null) call.function.arguments += part.function.arguments;
              }
              const reasoning = delta.reasoning_content || '', content = delta.content || '';
              if (reasoning || content) nchunks++;
              roundThink += reasoning; roundAnswer += content;
              think += reasoning; answer += content;
              paint(ui, think, answer);
            };
            while (true) {
              const {done, value} = await reader.read();
              if (done) break;
              armStall();
              buffer += decoder.decode(value, {stream:true});
              const lines = buffer.split('\n'); buffer = lines.pop();
              for (const line of lines) acceptEvent(line);
            }
            buffer += decoder.decode();
            if (buffer.trim()) acceptEvent(buffer.trim());
            assistantMsg = {content:roundAnswer, reasoning_content:roundThink};
            const nativeCalls = streamedCalls.filter(Boolean);
            if (nativeCalls.length) assistantMsg.tool_calls = nativeCalls;
          }
          paint(ui, think, answer);
          pendingCalls = canUseTools ? normalizeToolCalls(assistantMsg) : [];
        }

        if (pendingCalls.length) {
          appendRequestNotice(ui, `工具调用已达到 ${maxToolRounds} 轮上限。请缩小问题范围后重试。`);
          ui.stats.textContent = `工具调用已达到 ${maxToolRounds} 轮上限；已保留模型输出。`;
        }
        paint(ui, think, answer);
      };
'@
    $html = $html.Replace($insertionMarker, $toolLoop + "`r`n" + $insertionMarker)

    $oldBlockPattern = '(?s)      if \(calls\.length\) \{\r?\n.*?(?=      \} else \{\r?\n        answer = msg\.content \|\| ''''; think = msg\.reasoning_content \|\| '''';)'
    $oldBlockMatches = [regex]::Matches($html, $oldBlockPattern)
    if ($oldBlockMatches.Count -ne 1) {
        throw "Expected one Windows follow-up tool block, found $($oldBlockMatches.Count); refusing an ambiguous WebUI rewrite."
    }
    $newBlock = "      if (calls.length) {`r`n        await runWindowsToolLoop(calls, msg);`r`n"
    $html = [regex]::Replace($html, $oldBlockPattern, [Text.RegularExpressions.MatchEvaluator]{ param($match) $newBlock }, 1)
    [IO.File]::WriteAllText($WebIndexPath, $html, [Text.UTF8Encoding]::new($true))

    $skill = [IO.File]::ReadAllText($HistorySkillPath, [Text.Encoding]::UTF8)
    $answerRuleStart = $skill.IndexOf('使用本地检索后，最终回答必须', [StringComparison]::Ordinal)
    $answerRuleNext = if ($answerRuleStart -ge 0) { $skill.IndexOf('使用本地检索后，最终回答必须', $answerRuleStart + 1, [StringComparison]::Ordinal) } else { -1 }
    if ($answerRuleStart -lt 0 -or $answerRuleNext -ge 0) {
        throw "Expected exactly one history-answer rule; found start=$answerRuleStart next=$answerRuleNext path=$HistorySkillPath."
    }
    $newAnswerRule = @'
历史检索词必须直接对应用户本轮问题及当前原子事实：首轮从原问题选取最少且最相关的词（通常 2–4 个），不得把前序对话中的无关人名、时代或背景带入。若史料可能使用不同称谓或常见动词，可为同一对象、同一事实准备少量常见说法分组，逐组串行检索；每组都必须与问题强相关，不把不同人物、关系或事件混在一组，也不为凑数量重复同义 query。一次只执行一个原子问题的一组 query，先检查结果再决定是否需要下一组。

历史问题统一用现代白话回答（除逐字引用的原文外不写文言），固定按“背景—详细回答—总结”组织：背景交代人物/时代和问题所需背景；详细回答解释结论与证据，不超出检索原文；在详细回答中附一条简短、逐字摘录的出处原文，并标注《书名·篇章》；总结用简短白话直接回答用户问题。不得编造页码，不补全截断引文；未检索或证据不足时明确说明，不伪称已核实。
'@
    $lineStart = $skill.LastIndexOf("`n", $answerRuleStart)
    if ($lineStart -lt 0) { $lineStart = 0 } else { $lineStart++ }
    $lineEnd = $skill.IndexOf("`n", $answerRuleStart)
    $hasLineEnding = $lineEnd -ge 0
    if (-not $hasLineEnding) { $lineEnd = $skill.Length }
    $lineEnding = if ($hasLineEnding) { if ($skill.Contains("`r`n")) { "`r`n" } else { "`n" } } else { '' }
    $afterStart = if ($hasLineEnding) { $lineEnd + 1 } else { $lineEnd }
    $skill = $skill.Substring(0, $lineStart) + $newAnswerRule.TrimEnd() + $lineEnding + $skill.Substring($afterStart)
    [IO.File]::WriteAllText($HistorySkillPath, $skill, [Text.UTF8Encoding]::new($true))
}

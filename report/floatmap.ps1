$env:PATH="C:\texlive\2025\bin\windows;$env:PATH"
pdflatex -interaction=nonstopmode Phase2_Report.tex > $null; pdflatex -interaction=nonstopmode Phase2_Report.tex > $null
$aux = Get-Content Phase2_Report.aux
$pages = (pdfinfo Phase2_Report.pdf | Select-String 'Pages:\s+(\d+)').Matches[0].Groups[1].Value
$txt = @{}; for($p=1;$p -le $pages;$p++){ $txt[$p] = (pdftotext -f $p -l $p Phase2_Report.pdf - 2>$null | Out-String) -replace '\s+',' ' }
foreach($l in $aux){ if($l -match '\\newlabel\{((fig|tab):[^}]+)\}\{\{(\d+)\}\{(\d+)\}'){
  $lab=$matches[1]; $kind = if($matches[2] -eq 'fig'){'Fig.'}else{'Table'}; $num=$matches[3]; $fp=$matches[4]
  $refp = (1..$pages | ? { $txt[$_] -match "$kind[~ ]?$num(?!\d)" } | Select-Object -First 1)
  "{0,-16} #{1,-2} float p{2}  first-ref p{3}" -f $lab,$num,$fp,$refp } }


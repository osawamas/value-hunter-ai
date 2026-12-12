package jp.valuehunter.privatewatch;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Current fundamentals-based candidates, not restricted to new alert entrants. */
public final class CurrentCandidatesActivity extends Activity {
    private static final int INK=0xffedf1f7, MUTED=0xffa8b9cb, COPPER=0xffefc760;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        var root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff071320);
        setContentView(root);
        var title=new TextView(this);title.setText("現在の米国株 割安候補");
        title.setTextColor(Color.WHITE);title.setTextSize(22);title.setPadding(dp(18),dp(17),dp(16),dp(17));
        title.setBackground(new CopperWaveDrawable());root.addView(title);
        var explanation=new TextView(this);explanation.setTextColor(MUTED);explanation.setTextSize(13);
        explanation.setPadding(dp(20),dp(16),dp(20),dp(13));
        explanation.setMaxWidth(getResources().getDisplayMetrics().widthPixels-dp(12));
        explanation.setText("保存済みの米国株を読み込み中…");
        root.addView(explanation);
        var content=new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        root.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        root.addView(BrandNav.create(this,"相場"),new LinearLayout.LayoutParams(-1,-2));
        var context=getApplicationContext();
        new Thread(()->{
            try {
                var snapshot=CurrentCandidates.load(context);
                runOnUiThread(()->{
                    if(isDestroyed() || isFinishing())return;
                    explanation.setText("正式判定と参考候補を表示。株価は保存済みの終値です。");
                    render(content,snapshot);
                });
            } catch(Exception pending){
                runOnUiThread(()->{
                    if(isDestroyed() || isFinishing())return;
                    explanation.setText("株価と財務の照合待ち。保存済みのデータは保持されます。");
                });
            }
        },"saved-us-candidates").start();
    }

    private void render(LinearLayout root,CurrentCandidates.Snapshot snapshot){
        var countLabel=new TextView(this);
        int formal=(int)snapshot.rows().stream().filter(CurrentCandidates.Row::formal).count();
        countLabel.setText(snapshot.date()+" 米国取引日  ·  正式 "+formal
                +"件  /  参考 "+(snapshot.rows().size()-formal)+"件");
        countLabel.setTextColor(INK);countLabel.setTextSize(15);
        countLabel.setPadding(dp(16),dp(12),dp(16),dp(8));root.addView(countLabel);
        var search=new EditText(this);
        search.setSingleLine(true);search.setTextSize(15);
        search.setHint("銘柄コード・企業名で検索");
        var searchLayout=new LinearLayout.LayoutParams(-1,dp(52));
        searchLayout.setMargins(dp(14),dp(3),dp(14),dp(7));
        root.addView(search,searchLayout);
        var list=new ListView(this);list.setDividerHeight(dp(1));
        root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        var visible=new ArrayList<>(snapshot.rows());
        var adapter=new ArrayAdapter<CurrentCandidates.Row>(this,android.R.layout.simple_list_item_2,
                android.R.id.text1,visible){
            @Override public View getView(int pos,View old,ViewGroup parent){
                View item=super.getView(pos,old,parent);
                var row=getItem(pos);
                TextView top=item.findViewById(android.R.id.text1);
                TextView bottom=item.findViewById(android.R.id.text2);
                top.setText(row.code()+(row.name().isEmpty()?"":"  "+row.name()));
                top.setTextColor(INK);top.setTextSize(16);
                bottom.setText((row.formal()?row.grade():"参考候補")
                        +" · 米国 "+row.market()+" · 終値 $"+row.closeUsd()
                        +" · "+row.quantity()+"株 "+row.purchaseYen()+"円");
                bottom.setTextColor(COPPER);bottom.setTextSize(12);
                bottom.setSingleLine(false);
                item.setPadding(dp(14),dp(8),dp(14),dp(8));
                return item;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent,view,position,id)->{
            var row=adapter.getItem(position);
            new AlertDialog.Builder(this).setTitle(row.code()+(row.name().isEmpty()?"":" · "+row.name()))
                    .setMessage("米国 "+row.market()+" · 取引日 "+snapshot.date()
                            +"\n終値 $"+row.closeUsd()+"（"+snapshot.source()+"）"
                            +"\n終値取得 "+displayTime(snapshot.quoteFetched())
                            +"\nSEC財務の提出日 "+(row.filed().isEmpty()?"記録なし":row.filed())
                            +"\n"+(row.formal()?row.grade()+" · "+row.score()+"点":"参考候補")
                            +"\n根拠 "+(row.rationale().isEmpty()?"保存された詳細根拠なし":row.rationale())
                            +"\n購入 "+row.quantity()+"株 = "+row.purchaseYen()+"円（手数料除外）")
                    .setPositiveButton("閉じる",null).show();
        });
        search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){
                String query=s.toString().trim().toUpperCase(Locale.ROOT);
                visible.clear();
                for(var row:snapshot.rows()){
                    if(query.isEmpty()||row.code().toUpperCase(Locale.ROOT).contains(query)
                            ||row.name().toUpperCase(Locale.ROOT).contains(query))visible.add(row);
                }
                adapter.notifyDataSetChanged();
                countLabel.setText(snapshot.date()+" · "+visible.size()+"件表示 / "
                        +snapshot.rows().size()+"件");
            }
            public void afterTextChanged(Editable e){}
        });
    }
    private static String displayTime(String value){
        try {
            return java.time.Instant.parse(value).atZone(java.time.ZoneId.of("Asia/Tokyo"))
                    .format(java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm 'JST'"));
        } catch(java.time.format.DateTimeParseException invalid){
            return "記録なし";
        }
    }
}
